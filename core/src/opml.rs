//! Lists of podcasts as OPML files, which podcast apps use to hand them to each other.

use crate::cue::decode;
use crate::ebook::{reader, squeezed};
use crate::library::{BookLibrary, LibraryError};
use crate::podcasts::tidy;
use quick_xml::escape::{escape, resolve_html5_entity, unescape_with};
use quick_xml::events::{BytesStart, Event};
use std::collections::HashSet;

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ListedPodcast {
    pub title: String,
    pub url: String,
}

/// The podcasts in an OPML file, each one once and in whatever groups they are.  From a damaged file, those that
/// can still be read; none if it's another kind of file.
#[uniffi::export]
pub fn read_podcast_list(file: Vec<u8>) -> Vec<ListedPodcast> {
    let text = decode(&file);
    let mut r = reader(&text);
    let (mut found, mut seen, mut last) = (Vec::new(), HashSet::new(), 0);
    loop {
        match r.read_event() {
            Ok(Event::Start(e) | Event::Empty(e)) if e.local_name().as_ref().eq_ignore_ascii_case(b"outline") => {
                let Some(url) = value(&e, "xmlUrl").and_then(|a| tidy(&a).ok()) else { continue };
                if seen.insert(url.clone()) {
                    let title = ["title", "text"].iter().filter_map(|n| value(&e, n)).map(|t| squeezed(&t)).find(|t| !t.is_empty());
                    found.push(ListedPodcast { title: title.unwrap_or_else(|| "A podcast without a name".into()), url });
                }
            }
            Ok(Event::Eof) => return found,
            Ok(_) => {}
            // Carries on after the damage, as long as it gets further.
            Err(_) if r.buffer_position() > last => last = r.buffer_position(),
            Err(_) => return found,
        }
    }
}

/// Apps don't agree on capitals in the names.
fn value(e: &BytesStart, name: &str) -> Option<String> {
    let a = e.attributes().with_checks(false).flatten().find(|a| a.key.local_name().as_ref().eq_ignore_ascii_case(name.as_bytes()))?;
    let raw = String::from_utf8_lossy(&a.value).into_owned();
    Some(unescape_with(&raw, resolve_html5_entity).map(|v| v.into_owned()).unwrap_or(raw))
}

#[uniffi::export]
impl BookLibrary {
    /// The podcasts you follow, as an OPML file.
    pub fn podcast_list(&self) -> Result<String, LibraryError> {
        let mut out = String::from("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<opml version=\"2.0\">\n  <head>\n    <title>Podcasts from Talewind</title>\n  </head>\n  <body>\n");
        for p in self.podcasts()? {
            let title = escape(p.title.as_str());
            out += &format!("    <outline type=\"rss\" text=\"{title}\" title=\"{title}\" xmlUrl=\"{}\"/>\n", escape(p.url.as_str()));
        }
        Ok(out + "  </body>\n</opml>\n")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn read(s: &str) -> Vec<(String, String)> {
        read_podcast_list(s.as_bytes().to_vec()).into_iter().map(|p| (p.title, p.url)).collect()
    }

    fn pair(t: &str, u: &str) -> (String, String) {
        (t.into(), u.into())
    }

    #[test]
    fn reads_nested_groups_and_each_feed_once() {
        let list = r#"<?xml version="1.0"?><opml version="1.0"><head><title>Mine</title></head><body>
            <outline text="feeds"><outline text="News"><outline type="rss" text="Harbor &amp; Fog" xmlUrl="https://a.test/feed?x=1&amp;y=2" htmlUrl="https://a.test"/></outline>
            <outline text="Short" title="The Long Name" xmlurl="http://b.test/rss"></outline></outline>
            <OUTLINE TEXT="Again" XMLURL="https://a.test/feed?x=1&amp;y=2"/>
            <outline text="A link" htmlUrl="https://c.test"/><outline text=" " xmlUrl="d.test/rss"/><outline text="Bad" xmlUrl="javascript:alert(1)"/></body></opml>"#;
        assert_eq!(read(list), [
            pair("Harbor & Fog", "https://a.test/feed?x=1&y=2"),
            pair("The Long Name", "http://b.test/rss"),
            pair("A podcast without a name", "https://d.test/rss"),
        ]);
    }

    #[test]
    fn reads_what_it_can_of_damaged_files() {
        // Bare ampersands, a tag that never ends, and a file that was cut off.
        let list = r#"<opml><body><outline text="Cats & Dogs" xmlUrl="https://a.test/f?x=1&y=2"/></wrong><outline text="Two" xmlUrl="https://b.test/f"/><outline text="Cut" xmlUrl="https://c.te"#;
        assert_eq!(read(list), [pair("Cats & Dogs", "https://a.test/f?x=1&y=2"), pair("Two", "https://b.test/f")]);
        for other in ["", "hello", "<html><body>Hi</body></html>", "<opml/>", "\u{0}\u{1}<<<>>>"] {
            assert_eq!(read(other), [], "{other:?}");
        }
        assert_eq!(read_podcast_list(vec![0xff; 5000]), []);
    }

    #[test]
    fn what_it_writes_it_reads_again() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        assert!(read(&l.podcast_list().unwrap()).is_empty());
        for (t, u) in [("\"Quotes\" & <tags>", "https://a.test/f?x=1&y='2'"), ("Zoë’s 播客", "https://b.test/f")] {
            l.conn().execute("INSERT INTO podcasts (url, title, about) VALUES (?1, ?2, '')", [u, t]).unwrap();
        }
        let mut again = read(&l.podcast_list().unwrap());
        again.sort();
        assert_eq!(again, [pair("\"Quotes\" & <tags>", "https://a.test/f?x=1&y='2'"), pair("Zoë’s 播客", "https://b.test/f")]);
    }
}
