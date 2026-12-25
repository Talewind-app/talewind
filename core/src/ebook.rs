//! The ebook that goes with an audiobook.  Reads EPUB files into plain blocks of text and pictures, so each
//! app can show them in its own way.

use crate::chapters::AudioFile;
use crate::cue::decode;
use crate::library::{BookLibrary, LibraryError};
use crate::pdfs::{bare, NamedFile};
use crate::Chapter;
use quick_xml::escape::resolve_html5_entity;
use quick_xml::events::{BytesStart, Event};
use quick_xml::Reader;
use rusqlite::{params, Connection, OptionalExtension};
use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::Read;
use std::sync::{Arc, Mutex};
use zip::ZipArchive;

/// More than any real chapter or picture.  A damaged or hostile file could unpack to far more.
const MOST_BYTES: u64 = 64 << 20;

/// Ways of scrambling that only cover fonts, which Talewind doesn't use.
const FONTS_ONLY: [&str; 2] = ["http://www.idpf.org/2008/embedding", "http://ns.adobe.com/pdf/enc#RC"];

#[derive(Debug, Clone, PartialEq, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum EbookError {
    #[error("Talewind can't read this file. It isn't an EPUB, or it's damaged.")]
    Unreadable { detail: String },
    #[error("This ebook is protected against copying, so Talewind can't open it.")]
    Protected,
}

fn unreadable(e: impl ToString) -> EbookError {
    EbookError::Unreadable { detail: e.to_string() }
}

/// The ebook of a book, and where it was last open.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct BookEbook {
    pub book_id: i64,
    pub uri: String,
    pub name: String,
    pub part: u32,
    pub block: u32,
}

/// A line in the table of contents.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct EbookEntry {
    pub title: String,
    pub part: u32,
    /// A place inside the part, for `place_of`.
    pub anchor: Option<String>,
    /// 0 for the outermost.
    pub level: u32,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct EbookRun {
    pub text: String,
    pub bold: bool,
    pub italic: bool,
    /// The sentence this is part of, for `EbookTimes`.  Only where the ebook has times for the audio.
    pub spoken: Option<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum EbookBlock {
    /// A paragraph, or a heading from 1 (largest) to 6.  Its lines are split by `\n`.
    Text { runs: Vec<EbookRun>, heading: u8, quote: bool },
    Picture { path: String, about: Option<String> },
    /// A break between scenes.
    Line,
}

#[derive(uniffi::Object)]
pub struct Ebook {
    zip: Mutex<ZipArchive<File>>,
    title: Option<String>,
    /// The files to read, in order.
    parts: Vec<String>,
    /// For each part, the file with its times (a media overlay).
    overlays: Vec<Option<String>>,
    contents: Vec<EbookEntry>,
}

#[uniffi::export]
impl Ebook {
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Self, EbookError> {
        Self::from_file(File::open(path).map_err(unreadable)?)
    }

    /// Opens a file that Android has already opened, and closes it in the end.
    #[uniffi::constructor]
    pub fn open_fd(fd: i32) -> Result<Self, EbookError> {
        #[cfg(unix)]
        // SAFETY: the caller hands the descriptor over and doesn't use it again.
        return Self::from_file(unsafe { std::os::fd::FromRawFd::from_raw_fd(fd) });
        #[cfg(not(unix))]
        Err(unreadable(format!("no descriptors here: {fd}")))
    }

    pub fn title(&self) -> Option<String> {
        self.title.clone()
    }

    pub fn part_count(&self) -> u32 {
        self.parts.len() as u32
    }

    pub fn contents(&self) -> Vec<EbookEntry> {
        self.contents.clone()
    }

    pub fn part(&self, index: u32) -> Result<Vec<EbookBlock>, EbookError> {
        Ok(self.page(index)?.blocks)
    }

    /// The block in a part where an anchor is, or its first.
    pub fn place_of(&self, part: u32, anchor: String) -> u32 {
        self.page(part).ok().and_then(|p| p.anchors.get(&anchor).copied()).unwrap_or(0)
    }

    /// Whether the ebook says when its sentences are spoken.
    pub fn has_times(&self) -> bool {
        self.overlays.iter().any(Option::is_some)
    }

    /// When the sentences are spoken in this audiobook.  `None` if the ebook has no times, or if they are for
    /// other audio than this.
    pub fn times(&self, files: Vec<AudioFile>, chapters: Vec<Chapter>, duration_secs: f64) -> Option<Arc<EbookTimes>> {
        let parts = self.part_numbers();
        let mut clips = Vec::new();
        for overlay in self.overlays.iter().flatten().collect::<Vec<_>>() {
            if let Ok(bytes) = read(&mut self.zip.lock().unwrap(), overlay) {
                clips.extend(clips_in(&decode(&bytes), overlay, &parts));
            }
        }
        EbookTimes::new(clips, &files, &chapters, duration_secs).map(Arc::new)
    }

    pub fn picture(&self, path: String) -> Result<Vec<u8>, EbookError> {
        read(&mut self.zip.lock().unwrap(), &path)
    }
}

impl Ebook {
    fn from_file(file: File) -> Result<Self, EbookError> {
        let mut zip = ZipArchive::new(file).map_err(unreadable)?;
        if let Ok(locks) = read(&mut zip, "META-INF/encryption.xml") {
            let mut protected = false;
            elements(&decode(&locks), |name, e| {
                protected |= name == "EncryptionMethod" && !attr(e, "Algorithm").is_some_and(|a| FONTS_ONLY.contains(&a.as_str()));
            });
            if protected {
                return Err(EbookError::Protected);
            }
        }
        let mut package = None;
        elements(&decode(&read(&mut zip, "META-INF/container.xml")?), |name, e| {
            if name == "rootfile" && package.is_none() {
                package = attr(e, "full-path");
            }
        });
        let package = package.ok_or_else(|| unreadable("no package"))?;
        let opf = decode(&read(&mut zip, &package)?);

        struct Item {
            path: String,
            nav: bool,
            overlay: Option<String>,
        }
        let mut items: HashMap<String, Item> = HashMap::new();
        let (mut spine, mut ncx) = (Vec::new(), None);
        elements(&opf, |name, e| match name {
            "item" => {
                if let (Some(id), Some(href)) = (attr(e, "id"), attr(e, "href")) {
                    let nav = attr(e, "properties").is_some_and(|p| p.split_whitespace().any(|w| w == "nav"));
                    items.insert(id, Item { path: resolve(&package, &href).0, nav, overlay: attr(e, "media-overlay") });
                }
            }
            "spine" => ncx = attr(e, "toc"),
            "itemref" => spine.extend(attr(e, "idref")),
            _ => {}
        });
        let pages: Vec<&Item> = spine.iter().filter_map(|id| items.get(id)).collect();
        let parts: Vec<String> = pages.iter().map(|i| i.path.clone()).collect();
        let overlays = pages.iter().map(|i| Some(items.get(i.overlay.as_ref()?)?.path.clone())).collect();
        if parts.is_empty() {
            return Err(unreadable("no pages"));
        }
        let index = numbers(&parts);
        let list = items.values().find(|i| i.nav).or_else(|| items.get(ncx.as_ref()?)).map(|i| i.path.clone());
        let contents = list.and_then(|path| Some(table(&decode(&read(&mut zip, &path).ok()?), &path, &index))).unwrap_or_default();
        let title = first_text(&opf, "title");
        Ok(Self { zip: Mutex::new(zip), title, parts, overlays, contents })
    }

    fn part_numbers(&self) -> HashMap<&str, u32> {
        numbers(&self.parts)
    }

    fn page(&self, index: u32) -> Result<Page, EbookError> {
        let path = self.parts.get(index as usize).ok_or_else(|| unreadable("no such part"))?;
        let bytes = read(&mut self.zip.lock().unwrap(), path)?;
        let mut spoken = HashSet::new();
        if let Some(overlay) = &self.overlays[index as usize] {
            // Without its times, the text can still be read.
            if let Ok(times) = read(&mut self.zip.lock().unwrap(), overlay) {
                spoken.extend(clips_in(&decode(&times), overlay, &self.part_numbers()).into_iter().filter(|c| c.part == index).map(|c| c.anchor));
            }
        }
        Ok(page(&decode(&bytes), path, &spoken))
    }
}

fn numbers(parts: &[String]) -> HashMap<&str, u32> {
    parts.iter().enumerate().rev().map(|(i, p)| (p.as_str(), i as u32)).collect()
}

/// A sentence and its sound, as the ebook tells it.
#[derive(Debug, Clone, PartialEq)]
struct Clip {
    part: u32,
    anchor: String,
    audio: String,
    start: f64,
    end: Option<f64>,
}

fn clips_in(smil: &str, path: &str, parts: &HashMap<&str, u32>) -> Vec<Clip> {
    let mut clips = Vec::new();
    let (mut text, mut sound) = (None, None);
    elements(smil, |name, e| {
        match name {
            "par" => (text, sound) = (None, None),
            "text" => text = attr(e, "src").map(|s| resolve(path, &s)),
            "audio" => {
                let time = |a| attr(e, a).and_then(|t| clock(&t));
                sound = attr(e, "src").map(|s| (resolve(path, &s).0, time("clipBegin").unwrap_or(0.0), time("clipEnd")));
            }
            _ => return,
        }
        if text.is_some() && sound.is_some() {
            if let (Some((file, Some(anchor))), Some((audio, start, end))) = (text.take(), sound.take()) {
                if let Some(&part) = parts.get(file.as_str()) {
                    clips.push(Clip { part, anchor, audio, start, end });
                }
            }
        }
    });
    clips
}

/// Seconds in a time such as "0:01:30.5", "90.5s", "1.5min" or "500ms".
fn clock(t: &str) -> Option<f64> {
    let t = t.trim().trim_start_matches("npt=");
    let number = |s: &str| s.parse::<f64>().ok().filter(|n| n.is_finite() && *n >= 0.0);
    if t.contains(':') {
        return t.split(':').try_fold(0.0, |sum, p| Some(sum * 60.0 + number(p)?));
    }
    for (unit, secs) in [("ms", 0.001), ("min", 60.0), ("h", 3600.0), ("s", 1.0)] {
        if let Some(n) = t.strip_suffix(unit) {
            return Some(number(n)? * secs);
        }
    }
    number(t)
}

/// A sentence that's spoken at some time of the audiobook.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct EbookSpot {
    pub part: u32,
    pub sentence: String,
}

#[derive(Debug, uniffi::Object)]
pub struct EbookTimes {
    /// Start, end and sentence, by start.
    spots: Vec<(f64, f64, EbookSpot)>,
    starts: HashMap<(u32, String), f64>,
}

#[uniffi::export]
impl EbookTimes {
    /// What's being read at this time.  A short pause still belongs to the sentence before it.
    pub fn at(&self, secs: f64) -> Option<EbookSpot> {
        let i = self.spots.partition_point(|s| s.0 <= secs + 0.05).checked_sub(1)?;
        let (_, end, spot) = &self.spots[i];
        (secs < end + LONGEST_PAUSE).then(|| spot.clone())
    }

    pub fn start_of(&self, part: u32, sentence: String) -> Option<f64> {
        self.starts.get(&(part, sentence)).copied()
    }
}

const LONGEST_PAUSE: f64 = 10.0;

/// How far lengths may be apart for the same recording.  Files are often cut or joined a little differently.
const SLACK: f64 = 15.0;

/// How much of the audiobook the ebook must have times for.  Below that, it's likely another recording.
const ENOUGH: f64 = 0.8;

impl EbookTimes {
    fn new(clips: Vec<Clip>, files: &[AudioFile], chapters: &[Chapter], duration: f64) -> Option<Self> {
        // The ebook's own audio files in reading order, and how far each one is used.
        let mut sounds: Vec<(&str, f64)> = Vec::new();
        for c in &clips {
            let end = c.end.unwrap_or(c.start).max(c.start);
            match sounds.iter_mut().find(|s| s.0 == c.audio) {
                Some(s) => s.1 = s.1.max(end),
                None => sounds.push((&c.audio, end)),
            }
        }
        let starts = starts_of(&sounds, files, chapters, duration)?;
        let offsets: HashMap<&str, f64> = sounds.iter().zip(starts).map(|(s, at)| (s.0, at)).collect();
        let mut spots: Vec<(f64, f64, EbookSpot)> = clips
            .iter()
            .map(|c| {
                let offset = offsets[c.audio.as_str()];
                (offset + c.start, offset + c.end.unwrap_or(c.start), EbookSpot { part: c.part, sentence: c.anchor.clone() })
            })
            .collect();
        spots.sort_by(|a, b| a.0.total_cmp(&b.0));
        let starts = spots.iter().rev().map(|s| ((s.2.part, s.2.sentence.clone()), s.0)).collect();
        Some(Self { spots, starts })
    }
}

/// Where each of the ebook's audio files starts in the audiobook, or `None` if they aren't the same recording.
/// Tries the surest signs first.
fn starts_of(sounds: &[(&str, f64)], files: &[AudioFile], chapters: &[Chapter], duration: f64) -> Option<Vec<f64>> {
    if sounds.is_empty() || duration <= 0.0 || sounds.iter().map(|s| s.1).sum::<f64>() < duration * ENOUGH {
        return None;
    }
    // Start and length of each place a file could go to.
    let mut at = 0.0;
    let whole: Vec<(f64, f64)> = if files.len() < 2 {
        vec![(0.0, duration)]
    } else {
        files.iter().map(|f| ({ at += f.duration_secs; at - f.duration_secs }, f.duration_secs)).collect()
    };
    let fits = |places: &[(f64, f64)]| places.len() == sounds.len() && places.iter().zip(sounds).all(|(p, s)| s.1 <= p.1 + 2.0);
    let starts = |places: &[(f64, f64)]| Some(places.iter().map(|p| p.0).collect());

    // The same file names.
    let names: Vec<String> = files.iter().map(|f| bare(plain(&f.uri).rsplit('/').next().unwrap_or_default())).collect();
    let same: Option<Vec<(f64, f64)>> = sounds
        .iter()
        .map(|s| {
            let name = bare(s.0.rsplit('/').next().unwrap_or_default());
            let mut found = names.iter().zip(&whole).filter(|(n, _)| **n == name);
            found.next().filter(|_| found.next().is_none()).map(|(_, p)| *p)
        })
        .collect();
    if let Some(places) = same.filter(|p| fits(p)) {
        return starts(&places);
    }
    // As many files, or as many chapters.
    if fits(&whole) {
        return starts(&whole);
    }
    let parts: Vec<(f64, f64)> = chapters.iter().map(|c| (c.start, c.duration)).collect();
    if fits(&parts) {
        return starts(&parts);
    }
    // One after the other, if that comes to the same length.
    let total: f64 = sounds.iter().map(|s| s.1).sum();
    if (total - duration).abs() > SLACK {
        return None;
    }
    let mut at = 0.0;
    Some(sounds.iter().map(|s| { at += s.1; at - s.1 }).collect())
}

fn read(zip: &mut ZipArchive<File>, path: &str) -> Result<Vec<u8>, EbookError> {
    // Some makers don't mind the case of names.
    let name = match zip.index_for_name(path) {
        Some(_) => path.to_owned(),
        None => zip.file_names().find(|n| n.eq_ignore_ascii_case(path)).ok_or_else(|| unreadable(format!("{path} is missing")))?.to_owned(),
    };
    let mut bytes = Vec::new();
    zip.by_name(&name).map_err(unreadable)?.take(MOST_BYTES + 1).read_to_end(&mut bytes).map_err(unreadable)?;
    if bytes.len() as u64 > MOST_BYTES {
        return Err(unreadable(format!("{path} is too large")));
    }
    Ok(bytes)
}

/// Real ebooks are full of small mistakes, which other readers let pass too.
pub(crate) fn reader(text: &str) -> Reader<&[u8]> {
    let mut r = Reader::from_str(text);
    let c = r.config_mut();
    c.check_end_names = false;
    c.allow_unmatched_ends = true;
    c.allow_dangling_amp = true;
    r
}

fn local(e: &BytesStart) -> String {
    String::from_utf8_lossy(e.local_name().as_ref()).into_owned()
}

pub(crate) fn attr(e: &BytesStart, name: &str) -> Option<String> {
    let a = e.attributes().with_checks(false).flatten().find(|a| a.key.local_name().as_ref() == name.as_bytes())?;
    let raw = String::from_utf8_lossy(&a.value).into_owned();
    Some(quick_xml::escape::unescape_with(&raw, resolve_html5_entity).map(|v| v.into_owned()).unwrap_or(raw))
}

/// Calls `each` with every element, up to where the file is damaged.
fn elements(text: &str, mut each: impl FnMut(&str, &BytesStart)) {
    let mut r = reader(text);
    while let Ok(event) = r.read_event() {
        match event {
            Event::Start(e) | Event::Empty(e) => each(&local(&e), &e),
            Event::Eof => break,
            _ => {}
        }
    }
}

/// The text of an event, if it has any.
pub(crate) fn words(event: &Event) -> Option<String> {
    match event {
        Event::Text(t) => Some(String::from_utf8_lossy(t).into_owned()),
        Event::CData(t) => Some(String::from_utf8_lossy(t).into_owned()),
        Event::GeneralRef(r) => {
            if let Ok(Some(c)) = r.resolve_char_ref() {
                return Some(c.to_string());
            }
            let name = String::from_utf8_lossy(r).into_owned();
            Some(resolve_html5_entity(&name).map_or_else(|| format!("&{name};"), str::to_owned))
        }
        _ => None,
    }
}

pub(crate) fn squeezed(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn first_text(text: &str, wanted: &str) -> Option<String> {
    let (mut r, mut inside, mut found) = (reader(text), false, String::new());
    while let Ok(event) = r.read_event() {
        match &event {
            Event::Start(e) if local(e) == wanted => inside = true,
            Event::End(_) if inside => break,
            Event::Eof => break,
            _ if inside => found.extend(words(&event)),
            _ => {}
        }
    }
    Some(squeezed(&found)).filter(|t| !t.is_empty())
}

/// The table of contents, from an EPUB 3 navigation page or an EPUB 2 `ncx` file.
fn table(text: &str, path: &str, parts: &HashMap<&str, u32>) -> Vec<EbookEntry> {
    let mut entries: Vec<EbookEntry> = Vec::new();
    let mut r = reader(text);
    let (mut depth, mut title, mut target) = (0u32, None::<String>, None::<String>);
    // Navigation pages can also list pages and landmarks.
    let mut skipping = false;
    let mut add = |title: &str, href: &str, depth: u32| {
        let (file, anchor) = resolve(path, href);
        let title = squeezed(title);
        if let (Some(&part), false) = (parts.get(file.as_str()), title.is_empty()) {
            entries.push(EbookEntry { title, part, anchor, level: depth.saturating_sub(1) });
        }
    };
    while let Ok(event) = r.read_event() {
        match &event {
            Event::Start(e) | Event::Empty(e) => match local(e).as_str() {
                "nav" => skipping = attr(e, "type").is_some_and(|t| t != "toc"),
                "ol" | "navPoint" => depth += 1,
                "a" if !skipping => {
                    title = Some(String::new());
                    target = attr(e, "href");
                }
                "navLabel" => title = Some(String::new()),
                "content" => {
                    if let (Some(t), Some(src)) = (title.take(), attr(e, "src")) {
                        add(&t, &src, depth);
                    }
                }
                _ => {}
            },
            Event::End(e) => match e.local_name().as_ref() {
                b"nav" => skipping = false,
                b"ol" | b"navPoint" => depth = depth.saturating_sub(1),
                b"a" => {
                    if let (Some(t), Some(href)) = (title.take(), target.take()) {
                        add(&t, &href, depth);
                    }
                }
                _ => {}
            },
            Event::Eof => break,
            _ => {
                if let (Some(t), Some(w)) = (&mut title, words(&event)) {
                    t.push_str(&w);
                }
            }
        }
    }
    entries
}

/// Where a link in the file `from` leads: a file in the EPUB, and an anchor in it.
fn resolve(from: &str, link: &str) -> (String, Option<String>) {
    let (file, anchor) = match link.split_once('#') {
        Some((f, a)) => (f, Some(plain(a)).filter(|a| !a.is_empty())),
        None => (link, None),
    };
    if file.is_empty() {
        return (from.to_owned(), anchor);
    }
    let mut path: Vec<String> = if file.starts_with('/') { vec![] } else { from.split('/').map(str::to_owned).collect() };
    path.pop();
    for step in plain(file).split('/') {
        match step {
            "" | "." => {}
            ".." => drop(path.pop()),
            s => path.push(s.to_owned()),
        }
    }
    (path.join("/"), anchor)
}

/// Undoes the %20 and the like in links.
fn plain(link: &str) -> String {
    let b = link.as_bytes();
    let (mut out, mut i) = (Vec::with_capacity(b.len()), 0);
    while i < b.len() {
        let code = if b[i] == b'%' { b.get(i + 1..i + 3).and_then(|h| u8::from_str_radix(std::str::from_utf8(h).ok()?, 16).ok()) } else { None };
        out.push(code.unwrap_or(b[i]));
        i += if code.is_some() { 3 } else { 1 };
    }
    String::from_utf8_lossy(&out).into_owned()
}

#[derive(Default)]
struct Page {
    blocks: Vec<EbookBlock>,
    /// The block at or after each element with an id.
    anchors: HashMap<String, u32>,
}

/// How text looks inside an element, together with everything around it.
#[derive(Clone, Copy, Default)]
struct Look {
    bold: bool,
    italic: bool,
    heading: u8,
    quote: bool,
    /// Line breaks and spaces count.
    kept: bool,
    hidden: bool,
    /// Which of the spoken sentences, by its place in `Builder::spoken`.
    spoken: Option<usize>,
}

#[derive(Default)]
struct Builder {
    page: Page,
    spoken: Vec<String>,
    runs: Vec<EbookRun>,
    /// Of the block being built.
    heading: u8,
    quote: bool,
    /// Anchors since the last block was finished.
    waiting: Vec<String>,
}

impl Builder {
    fn text(&mut self, text: &str, look: Look) {
        let mut out = String::new();
        let mut last = self.runs.last().and_then(|r| r.text.chars().last());
        for c in text.chars() {
            // A no-break space isn't white space here, so it stays.
            let space = c.is_ascii_whitespace();
            if space && !look.kept {
                if last.is_none_or(|l| l == ' ' || l == '\n') {
                    continue;
                }
                out.push(' ');
                last = Some(' ');
            } else if c != '\r' && c != '\u{ad}' {
                out.push(c);
                last = Some(c);
            }
        }
        if out.is_empty() {
            return;
        }
        if self.runs.is_empty() {
            (self.heading, self.quote) = (look.heading, look.quote);
        }
        let spoken = look.spoken.map(|i| self.spoken[i].clone());
        match self.runs.last_mut() {
            Some(r) if (r.bold, r.italic, &r.spoken) == (look.bold, look.italic, &spoken) => r.text.push_str(&out),
            _ => self.runs.push(EbookRun { text: out, bold: look.bold, italic: look.italic, spoken }),
        }
    }

    fn end_block(&mut self) {
        let mut runs = std::mem::take(&mut self.runs);
        while let Some(r) = runs.last_mut() {
            r.text.truncate(r.text.trim_end().len());
            if !r.text.is_empty() {
                break;
            }
            runs.pop();
        }
        if !runs.is_empty() {
            self.push(EbookBlock::Text { runs, heading: self.heading, quote: self.quote });
        }
    }

    fn push(&mut self, block: EbookBlock) {
        self.place_anchors(self.page.blocks.len());
        self.page.blocks.push(block);
    }

    fn place_anchors(&mut self, at: usize) {
        for a in self.waiting.drain(..) {
            self.page.anchors.entry(a).or_insert(at as u32);
        }
    }

    fn finish(mut self) -> Page {
        self.end_block();
        self.place_anchors(self.page.blocks.len().saturating_sub(1));
        self.page
    }
}

fn is_block(name: &str) -> bool {
    matches!(
        name,
        "p" | "div" | "h1" | "h2" | "h3" | "h4" | "h5" | "h6" | "li" | "ul" | "ol" | "blockquote" | "section" | "article" | "aside" | "header" | "footer"
            | "table" | "tr" | "dl" | "dt" | "dd" | "figure" | "figcaption" | "pre" | "body" | "nav" | "main" | "address"
    )
}

/// `spoken` are the ids of the elements that have a time.
fn page(text: &str, path: &str, spoken: &HashSet<String>) -> Page {
    let mut b = Builder::default();
    let mut r = reader(text);
    let mut open: Vec<(String, Look)> = Vec::new();
    while let Ok(event) = r.read_event() {
        let mut look = open.last().map(|o| o.1).unwrap_or_default();
        match &event {
            Event::Start(e) | Event::Empty(e) => {
                let name = local(e).to_ascii_lowercase();
                if is_block(&name) {
                    b.end_block();
                }
                // Old pages mark places with <a name="...">.
                let id = attr(e, "id").or_else(|| attr(e, "name").filter(|_| name == "a"));
                if let Some(id) = id.as_ref().filter(|i| spoken.contains(*i)) {
                    look.spoken = Some(b.spoken.len());
                    b.spoken.push(id.clone());
                }
                b.waiting.extend(id);
                match name.as_str() {
                    "br" if !look.hidden => b.text("\n", Look { kept: true, ..look }),
                    "hr" if !look.hidden => {
                        b.end_block();
                        b.push(EbookBlock::Line);
                    }
                    "img" | "image" if !look.hidden => {
                        if let Some(src) = attr(e, "src").or_else(|| attr(e, "href")).filter(|s| !s.contains(':')) {
                            b.end_block();
                            b.push(EbookBlock::Picture { path: resolve(path, &src).0, about: attr(e, "alt").map(|a| squeezed(&a)).filter(|a| !a.is_empty()) });
                        }
                    }
                    "td" | "th" if !look.hidden => b.text(" ", look),
                    _ => {}
                }
                // These never have an end in HTML, and some EPUBs are written that way.
                let single = matches!(name.as_str(), "br" | "hr" | "img" | "meta" | "link" | "col" | "wbr" | "input");
                if single || matches!(event, Event::Empty(_)) {
                    continue;
                }
                match name.as_str() {
                    "b" | "strong" | "th" => look.bold = true,
                    "i" | "em" | "cite" => look.italic = true,
                    "blockquote" => look.quote = true,
                    "pre" => look.kept = true,
                    // Readings above Japanese words would end up between them.
                    "head" | "script" | "style" | "rt" | "rp" => look.hidden = true,
                    h if h.len() == 2 && h.starts_with('h') && (b'1'..=b'6').contains(&h.as_bytes()[1]) => look.heading = h.as_bytes()[1] - b'0',
                    _ => {}
                }
                if attr(e, "hidden").is_some() {
                    look.hidden = true;
                }
                open.push((name, look));
            }
            Event::End(e) => {
                let name = String::from_utf8_lossy(e.local_name().as_ref()).to_ascii_lowercase();
                if is_block(&name) {
                    b.end_block();
                }
                // Whatever was left open inside it ends too.
                if let Some(i) = open.iter().rposition(|o| o.0 == name) {
                    open.truncate(i);
                }
            }
            Event::Eof => break,
            _ => {
                if let (false, Some(w)) = (look.hidden, words(&event)) {
                    b.text(&w, look);
                }
            }
        }
    }
    b.finish()
}

pub(crate) fn prepare(c: &Connection) -> rusqlite::Result<()> {
    c.execute_batch(
        "CREATE TABLE IF NOT EXISTS book_ebooks (
           book_id INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
           uri TEXT NOT NULL,
           name TEXT NOT NULL,
           part INTEGER NOT NULL DEFAULT 0,
           block INTEGER NOT NULL DEFAULT 0
         );",
    )
}

/// Books that are joined keep the first one's ebook, and the first part of a split book gets it.
pub(crate) fn copy_to(c: &Connection, from: i64, to: i64) -> rusqlite::Result<()> {
    c.execute("INSERT OR IGNORE INTO book_ebooks (book_id, uri, name, part, block) SELECT ?2, uri, name, part, block FROM book_ebooks WHERE book_id = ?1", [from, to])?;
    Ok(())
}

#[uniffi::export]
impl BookLibrary {
    pub fn ebook(&self, book: i64) -> Result<Option<BookEbook>, LibraryError> {
        Ok(self
            .conn()
            .query_row("SELECT book_id, uri, name, part, block FROM book_ebooks WHERE book_id = ?1", [book], |r| {
                Ok(BookEbook { book_id: r.get(0)?, uri: r.get(1)?, name: r.get(2)?, part: r.get(3)?, block: r.get(4)? })
            })
            .optional()?)
    }

    /// The books that have an ebook.
    pub fn books_with_ebooks(&self) -> Result<Vec<i64>, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare("SELECT book_id FROM book_ebooks")?;
        let all = s.query_map([], |r| r.get(0))?.collect::<Result<_, _>>()?;
        Ok(all)
    }

    /// Gives a book its ebook, in place of the one it had.  The same file again keeps its place.
    pub fn set_ebook(&self, book: i64, file: NamedFile) -> Result<(), LibraryError> {
        self.conn().execute(
            "INSERT INTO book_ebooks (book_id, uri, name) VALUES (?1, ?2, ?3)
             ON CONFLICT (book_id) DO UPDATE SET part = CASE WHEN uri = excluded.uri THEN part ELSE 0 END,
               block = CASE WHEN uri = excluded.uri THEN block ELSE 0 END, uri = excluded.uri, name = excluded.name",
            params![book, file.uri, file.name],
        )?;
        Ok(())
    }

    /// The file itself stays where it is.
    pub fn remove_ebook(&self, book: i64) -> Result<(), LibraryError> {
        self.conn().execute("DELETE FROM book_ebooks WHERE book_id = ?1", [book])?;
        Ok(())
    }

    pub fn set_ebook_place(&self, book: i64, part: u32, block: u32) -> Result<(), LibraryError> {
        self.conn().execute("UPDATE book_ebooks SET part = ?2, block = ?3 WHERE book_id = ?1", params![book, part, block])?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Seek, Write};
    use zip::write::SimpleFileOptions;

    fn epub(files: &[(&str, &str)]) -> Result<Ebook, EbookError> {
        static NEXT: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
        let n = NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let path = std::env::temp_dir().join(format!("talewind-test-{}-{n}.epub", std::process::id()));
        let mut file = File::options().read(true).write(true).create(true).truncate(true).open(&path).unwrap();
        let mut zip = zip::ZipWriter::new(&mut file);
        for (name, text) in files {
            zip.start_file(*name, SimpleFileOptions::default()).unwrap();
            zip.write_all(text.as_bytes()).unwrap();
        }
        zip.finish().unwrap();
        file.rewind().unwrap();
        let book = Ebook::from_file(file);
        let _ = std::fs::remove_file(&path);
        book
    }

    const CONTAINER: (&str, &str) = ("META-INF/container.xml", r#"<container><rootfiles><rootfile full-path="OEBPS/book.opf"/></rootfiles></container>"#);

    fn text(blocks: &[EbookBlock]) -> Vec<String> {
        blocks
            .iter()
            .map(|b| match b {
                EbookBlock::Text { runs, .. } => runs.iter().map(|r| r.text.as_str()).collect(),
                EbookBlock::Picture { path, .. } => format!("[{path}]"),
                EbookBlock::Line => "---".into(),
            })
            .collect()
    }

    #[test]
    fn reads_an_epub_3_in_order() {
        let b = epub(&[
            CONTAINER,
            (
                "OEBPS/book.opf",
                r#"<package xmlns:dc="x"><metadata><dc:title>Tea &amp; Tides</dc:title></metadata><manifest>
                <item id="n" href="nav.xhtml" properties="nav"/><item id="b" href="text/two.xhtml"/><item id="a" href="text/one%20a.xhtml"/></manifest>
                <spine><itemref idref="a"/><itemref idref="missing"/><itemref idref="b"/></spine></package>"#,
            ),
            (
                "OEBPS/nav.xhtml",
                r##"<html><body><nav epub:type="landmarks"><ol><li><a href="text/two.xhtml">Start</a></li></ol></nav><nav epub:type="toc"><ol>
                <li><a href="text/one%20a.xhtml">One</a><ol><li><a href="text/one%20a.xhtml#mid">The <i>middle</i></a></li></ol></li>
                <li><a href="text/two.xhtml">Two</a></li><li><a href="gone.xhtml">Gone</a></li></ol></nav></body></html>"##,
            ),
            ("OEBPS/text/one a.xhtml", r#"<html><body><h1>One</h1><p>First.</p><p id="mid">Second.</p></body></html>"#),
            ("OEBPS/Text/Two.xhtml", "<html><body><p>Third.</p></body></html>"),
        ])
        .unwrap();
        assert_eq!((b.title().as_deref(), b.part_count()), (Some("Tea & Tides"), 2));
        assert_eq!(text(&b.part(0).unwrap()), ["One", "First.", "Second."]);
        assert_eq!(text(&b.part(1).unwrap()), ["Third."]);
        let c: Vec<_> = b.contents().into_iter().map(|e| (e.title, e.part, e.level, e.anchor)).collect();
        assert_eq!(c, [("One".into(), 0, 0, None), ("The middle".into(), 0, 1, Some("mid".into())), ("Two".into(), 1, 0, None)]);
        assert_eq!((b.place_of(0, "mid".into()), b.place_of(0, "none".into())), (2, 0));
        assert!(b.part(2).is_err());
    }

    #[test]
    fn reads_an_epub_2_table_of_contents() {
        let b = epub(&[
            CONTAINER,
            ("OEBPS/book.opf", r#"<package><manifest><item id="t" href="toc.ncx"/><item id="a" href="a.html"/></manifest><spine toc="t"><itemref idref="a"/></spine></package>"#),
            (
                "OEBPS/toc.ncx",
                r#"<ncx><docTitle><text>Not this</text></docTitle><navMap><navPoint><navLabel><text>Part I</text></navLabel><content src="a.html"/>
                <navPoint><navLabel><text>Ch. 1</text></navLabel><content src="a.html#c1"/></navPoint></navPoint></navMap></ncx>"#,
            ),
            ("OEBPS/a.html", "<p>Hi</p>"),
        ])
        .unwrap();
        let c: Vec<_> = b.contents().into_iter().map(|e| (e.title, e.level)).collect();
        assert_eq!(c, [("Part I".into(), 0), ("Ch. 1".into(), 1)]);
    }

    #[test]
    fn keeps_looks_and_tidies_spaces() {
        let p = page(
            "<html><head><title>No</title></head><body><p>\n  A  <b>bold</b>\n <i>and <b>both</b></i>,&nbsp;caf&eacute; &#8212; R&amp;D.</p>\
             <blockquote><p>Quoted<br/>twice </p></blockquote><hr/><img src='../pics/map%201.png' alt=' A  map '/><p> </p><h2>Next</h2></body></html>",
            "text/a.xhtml",
            &HashSet::new(),
        );
        let run = |text: &str, bold, italic| EbookRun { text: text.into(), bold, italic, spoken: None };
        assert_eq!(
            p.blocks,
            [
                EbookBlock::Text {
                    runs: vec![run("A ", false, false), run("bold", true, false), run(" ", false, false), run("and ", false, true), run("both", true, true), run(",\u{a0}café — R&D.", false, false)],
                    heading: 0,
                    quote: false,
                },
                EbookBlock::Text { runs: vec![run("Quoted\ntwice", false, false)], heading: 0, quote: true },
                EbookBlock::Line,
                EbookBlock::Picture { path: "pics/map 1.png".into(), about: Some("A map".into()) },
                EbookBlock::Text { runs: vec![run("Next", false, false)], heading: 2, quote: false },
            ]
        );
    }

    #[test]
    fn gets_through_careless_pages() {
        let p = page("<body><p>One<p>Two <b>bold<br>line</p><p>Fish & chips &unknown; x</i></p></div><p>Last", "a.html", &HashSet::new());
        assert_eq!(text(&p.blocks), ["One", "Two bold\nline", "Fish & chips &unknown; x", "Last"]);
        let EbookBlock::Text { runs, .. } = &p.blocks[2] else { panic!() };
        assert!(!runs[0].bold);
    }

    #[test]
    fn says_why_a_file_wont_open() {
        assert!(matches!(Ebook::open("/nowhere.epub".into()), Err(EbookError::Unreadable { .. })));
        assert!(matches!(epub(&[("hello.txt", "hi")]), Err(EbookError::Unreadable { .. })));
        let opf = ("OEBPS/book.opf", r#"<package><manifest><item id="a" href="a.html"/></manifest><spine><itemref idref="a"/></spine></package>"#);
        let lock = |how: &str| format!(r#"<encryption><EncryptedData><EncryptionMethod Algorithm="{how}"/></EncryptedData></encryption>"#);
        let with = |how: &str| epub(&[CONTAINER, opf, ("META-INF/encryption.xml", &lock(how)), ("OEBPS/a.html", "<p>Hi</p>")]);
        assert_eq!(with("http://www.w3.org/2001/04/xmlenc#aes128-cbc").err(), Some(EbookError::Protected));
        assert_eq!(with(FONTS_ONLY[0]).unwrap().part_count(), 1);
    }

    fn file(name: &str, duration_secs: f64) -> AudioFile {
        AudioFile { uri: format!("content://x/document/Books%2F{name}"), title: "Tag".into(), duration_secs, chapters: vec![] }
    }

    #[test]
    fn finds_the_sentence_being_read() {
        let b = epub(&[
            CONTAINER,
            (
                "OEBPS/book.opf",
                r#"<package><manifest><item id="a" href="a.html" media-overlay="sa"/><item id="b" href="b.html" media-overlay="sb"/><item id="c" href="c.html"/>
                <item id="sa" href="smil/a.smil"/><item id="sb" href="smil/b.smil"/></manifest><spine><itemref idref="a"/><itemref idref="c"/><itemref idref="b"/></spine></package>"#,
            ),
            ("OEBPS/a.html", r#"<body><p>Before <span id="s1">One <i>is</i></span> <span id="s2">Two</span></p><p id="s3">Three</p></body>"#),
            ("OEBPS/b.html", r#"<p id="s1">Four</p>"#),
            ("OEBPS/c.html", r#"<p id="s1">Silent</p>"#),
            (
                "OEBPS/smil/a.smil",
                r#"<smil><body><seq epub:textref="../a.html"><par><text src="../a.html#s1"/><audio src="../au/1.mp3" clipBegin="0:00:01" clipEnd="0:00:10.5"/></par>
                <par><audio src="../au/1.mp3" clipBegin="10.5s" clipEnd="20000ms"/><text src="../a.html#s2"/></par>
                <par><text src="../a.html#s3"/><audio src="../au/1.mp3" clipBegin="00:20" clipEnd="0.5min"/></par><par><text src="../a.html#s9"/></par></seq></body></smil>"#,
            ),
            ("OEBPS/smil/b.smil", r#"<smil><par><text src="../b.html#s1"/><audio src="../au/2.mp3" clipBegin="0" clipEnd="28s"/></par></smil>"#),
        ])
        .unwrap();
        assert!(b.has_times());
        let EbookBlock::Text { runs, .. } = &b.part(0).unwrap()[0] else { panic!() };
        let said: Vec<_> = runs.iter().map(|r| (r.text.as_str(), r.spoken.as_deref())).collect();
        assert_eq!(said, [("Before ", None), ("One ", Some("s1")), ("is", Some("s1")), (" ", None), ("Two", Some("s2"))]);

        let t = b.times(vec![file("a.mp3", 32.0), file("b.mp3", 30.0)], vec![], 62.0).unwrap();
        let at = |secs| t.at(secs).map(|s| (s.part, s.sentence));
        assert_eq!(at(0.0), None);
        assert_eq!(at(1.0), Some((0, "s1".into())));
        assert_eq!(at(10.5), Some((0, "s2".into())));
        assert_eq!(at(31.0), Some((0, "s3".into())));
        assert_eq!(at(32.0), Some((2, "s1".into())));
        assert_eq!((t.start_of(2, "s1".into()), t.start_of(1, "s1".into())), (Some(32.0), None));
        assert!(b.times(vec![file("a.mp3", 32.0), file("b.mp3", 300.0)], vec![], 332.0).is_none());
        let plain = epub(&[CONTAINER, ("OEBPS/book.opf", r#"<package><manifest><item id="a" href="a.html"/></manifest><spine><itemref idref="a"/></spine></package>"#)]).unwrap();
        assert!(!plain.has_times() && plain.times(vec![], vec![], 62.0).is_none());
    }

    #[test]
    fn matches_the_ebooks_audio_to_the_audiobook() {
        let two = [("au/01.mp3", 98.0), ("au/02.mp3", 199.0)];
        let chapters = |lengths: &[f64]| {
            let mut at = 0.0;
            lengths.iter().map(|&d| Chapter { title: "C".into(), start: { at += d; at - d }, duration: d }).collect::<Vec<_>>()
        };
        // Names win over order.
        assert_eq!(starts_of(&two, &[file("02.m4a", 200.0), file("01.m4a", 100.0)], &[], 300.0), Some(vec![200.0, 0.0]));
        assert_eq!(starts_of(&two, &[file("x.mp3", 100.0), file("y.mp3", 200.0)], &[], 300.0), Some(vec![0.0, 100.0]));
        assert_eq!(starts_of(&two, &[file("x.m4b", 300.0)], &chapters(&[100.0, 200.0]), 300.0), Some(vec![0.0, 100.0]));
        assert_eq!(starts_of(&two, &[], &chapters(&[50.0, 100.0, 150.0]), 300.0), Some(vec![0.0, 98.0]));
        assert_eq!(starts_of(&[("all.mp3", 299.0)], &[file("x.m4b", 300.0)], &[], 300.0), Some(vec![0.0]));
        // Other recordings: too long, too short, or cut in another way.
        assert_eq!(starts_of(&two, &[file("x.m4b", 200.0)], &[], 200.0), None);
        assert_eq!(starts_of(&two, &[file("x.m4b", 900.0)], &[], 900.0), None);
        assert_eq!(starts_of(&two, &[file("x.mp3", 165.0), file("y.mp3", 165.0)], &[], 330.0), None);
        assert_eq!(starts_of(&[], &[], &[], 300.0), None);
    }

    #[test]
    fn reads_every_way_to_write_a_time() {
        let all = ["1:02:03.5", "02:03", "7.75", "7.75s", "250ms", "1.5min", "2h", "npt=4s", "", "x", "-3s"].map(clock);
        assert_eq!(all, [Some(3723.5), Some(123.0), Some(7.75), Some(7.75), Some(0.25), Some(90.0), Some(7200.0), Some(4.0), None, None, None]);
    }

    #[test]
    fn a_book_keeps_its_ebook_and_place() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let ids: Vec<i64> = ["a", "b"].iter().map(|n| l.add_book(n.to_string(), None, format!("u:{n}"), 10.0).unwrap().id).collect();
        let f = |n: &str| NamedFile { uri: format!("e:{n}"), name: n.into() };
        l.set_ebook(ids[0], f("One")).unwrap();
        l.set_ebook_place(ids[0], 3, 7).unwrap();
        l.set_ebook(ids[0], f("One")).unwrap();
        l.set_ebook(ids[1], f("Two")).unwrap();
        let joined = l.combine(&ids, "Both".into()).unwrap().unwrap().id;
        let e = l.ebook(joined).unwrap().unwrap();
        assert_eq!((e.name.as_str(), e.part, e.block), ("One", 3, 7));
        assert_eq!(l.books_with_ebooks().unwrap(), [joined]);
        l.set_ebook(joined, f("Two")).unwrap();
        assert_eq!(l.ebook(joined).unwrap().unwrap().part, 0);
        l.remove_ebook(joined).unwrap();
        assert_eq!(l.ebook(joined).unwrap(), None);
    }
}
