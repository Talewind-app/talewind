//! Plays speech faster or slower without changing its pitch.
//!
//! The output is made of short pieces of the recording (WSOLA), taken further apart to go faster or
//! closer together to go slower. Each piece may shift a little, to where its waves line up best with
//! the end of the piece before it, and the two are crossfaded.
//!
//! When it goes faster, not everything is squeezed equally. Short sounds such as consonants carry the
//! words and are lost first, so moments where the sound changes quickly get more time and long
//! steady ones less. Within about a second it evens out to the chosen speed.
//!
//! The words can also be kept slower than the whole. Then pauses are shortened to make up for it, by
//! as much as that takes but never to nothing, so a book with few pauses takes a little longer.

use std::collections::VecDeque;
use std::f32::consts::PI;
use std::sync::Mutex;

/// How long a piece is, how much of it is crossfaded, and how far it may shift either way.
/// Chosen by how many words a speech recognizer still got at 3x. Longer pieces skip more between them.
const PIECE_SECS: f64 = 0.010;
const FADE_SECS: f64 = 0.008;
const SHIFT_SECS: f64 = 0.010;
/// The matching is first done on sound thinned out to about this rate, which is enough for voices.
const COARSE_RATE: usize = 8_000;
/// The steps in which the recording is looked at to share out the time.
const STEP_SECS: f64 = 0.010;
/// Steps on either side that one step is compared with.
const AROUND: usize = 50;
/// A step's own change is measured with the steps this close to it.
const NEAR: usize = 2;
const BANDS: usize = 16;
const LOWEST_HZ: f64 = 200.0;
const HIGHEST_HZ: f64 = 8_000.0;
/// Sound this far below the loudest around it counts as silence.
const SILENCE_DB: f32 = 45.0;
/// Sound this far below the voice is part of a pause. The voice's loudness is remembered through
/// the pause, fading this much with every step.
const PAUSE_DB: f32 = 30.0;
const VOICE_FADE_DB: f32 = 0.03;
/// Steps at both ends of a pause that aren't shortened, so words keep their beginnings and ends.
/// It also takes a pause of more than twice this to shorten anything.
const PAUSE_EDGE: usize = 5;
/// The most a pause is shortened, compared with the words.
const SHORTEST_PAUSE: f64 = 1.0 / 5.0;
/// Pauses to come make up for at most this much. A long one after a stretch without any stays a pause.
const MOST_OWED_SECS: f64 = 1.0;

pub struct Stretch {
    channels: usize,
    piece: usize,
    fade: usize,
    shift: usize,
    thin: usize,
    pace: Pace,
    /// Interleaved sound that may still be needed. Its first frame is frame `dropped` of the input.
    input: Vec<i16>,
    /// The same sound with its channels mixed, for matching.
    mono: Vec<f32>,
    dropped: usize,
    received: usize,
    finished: bool,
    /// Pieces laid down so far.
    pieces: usize,
    /// Where the piece before would go on, in input frames.
    next: usize,
    output: Vec<i16>,
}

impl Stretch {
    /// `words` is the speed of the words, at most `speed`.
    pub fn new(rate: usize, channels: usize, speed: f64, words: f64) -> Self {
        let frames = |secs: f64| ((rate as f64 * secs) as usize).max(1);
        Stretch {
            channels,
            piece: frames(PIECE_SECS),
            fade: frames(FADE_SECS),
            shift: frames(SHIFT_SECS),
            thin: (rate / COARSE_RATE).max(1),
            pace: Pace::new(rate, speed, words.min(speed)),
            input: Vec::new(),
            mono: Vec::new(),
            dropped: 0,
            received: 0,
            finished: false,
            pieces: 0,
            next: 0,
            output: Vec::new(),
        }
    }

    pub fn push(&mut self, samples: &[i16]) {
        self.add(samples);
        self.received = self.dropped + self.mono.len();
        self.pace.update(&self.mono, self.dropped, false);
        self.work();
    }

    /// Plays out what's left, once there's no more input. It ends with the very end of the input, so
    /// sound that goes on from there, at another speed for example, follows without a click.
    pub fn finish(&mut self) {
        self.finished = true;
        let last = self.received.saturating_sub(self.piece);
        // Silence after the end lets the last pieces through.
        self.add(&vec![0; (self.piece + self.fade + self.shift * 2 + self.pace.step * 4) * self.channels]);
        self.pace.update(&self.mono, self.dropped, true);
        while self.pace.at(self.pieces * self.piece).is_some_and(|at| at < last) && self.lay_piece() {}
        if self.received > self.dropped {
            self.lay(last.max(self.dropped));
            let beyond = self.next.saturating_sub(self.received) * self.channels;
            self.output.truncate(self.output.len().saturating_sub(beyond));
        }
    }

    /// The sound made since the last call.
    pub fn take(&mut self) -> Vec<i16> {
        std::mem::take(&mut self.output)
    }

    /// How many frames of the input the sound made so far stands for.
    pub fn consumed(&self) -> usize {
        if self.finished {
            return self.received;
        }
        self.pace.at(self.pieces * self.piece).unwrap_or(self.next).min(self.received)
    }

    fn add(&mut self, samples: &[i16]) {
        self.input.extend_from_slice(samples);
        self.mono.extend(samples.chunks_exact(self.channels).map(|f| f.iter().map(|&s| s as f32).sum::<f32>() / self.channels as f32));
    }

    fn work(&mut self) {
        while self.lay_piece() {}
        let target = self.pace.at(self.pieces * self.piece).unwrap_or(self.next);
        let keep = self.next.min(target.saturating_sub(self.shift)).min(self.pace.looks_from());
        // Only now and then: moving the rest down costs time.
        if keep > self.dropped + self.piece * 16 {
            self.mono.drain(..keep - self.dropped);
            self.input.drain(..(keep - self.dropped) * self.channels);
            self.dropped = keep;
        }
        self.pace.forget(self.pieces * self.piece);
    }

    fn lay_piece(&mut self) -> bool {
        let Some(target) = self.pace.at(self.pieces * self.piece) else { return false };
        if (target + self.shift).max(self.next) + self.piece + self.fade > self.dropped + self.mono.len() {
            return false;
        }
        self.lay(if self.pieces == 0 { 0 } else { self.best_match(target) });
        true
    }

    fn lay(&mut self, from: usize) {
        let ch = self.channels;
        let (old, new) = ((self.next - self.dropped) * ch, (from - self.dropped) * ch);
        let fade = if from == self.next || self.pieces == 0 { 0 } else { self.fade };
        for i in 0..fade {
            let w = 0.5 - 0.5 * (PI * (i as f32 + 0.5) / fade as f32).cos();
            for c in i * ch..(i + 1) * ch {
                let (a, b) = (self.input[old + c] as f32, self.input[new + c] as f32);
                self.output.push((a + (b - a) * w).round() as i16);
            }
        }
        self.output.extend_from_slice(&self.input[new + fade * ch..new + self.piece * ch]);
        self.next = from + self.piece;
        self.pieces += 1;
    }

    /// The start near `target` whose sound is most like how the piece before goes on.
    fn best_match(&self, target: usize) -> usize {
        let low = target.saturating_sub(self.shift).max(self.dropped);
        let high = target + self.shift;
        let coarse = self.search(low, high, self.thin, target);
        let (low, high) = (coarse.saturating_sub(self.thin).max(low), (coarse + self.thin).min(high));
        self.search(low, high, 1, coarse)
    }

    /// Tries every `step`th start, comparing every `step`th frame. In silence it's `otherwise`.
    fn search(&self, low: usize, high: usize, step: usize, otherwise: usize) -> usize {
        let old = &self.mono[self.next - self.dropped..][..self.fade];
        let mut best = (0f32, otherwise);
        for at in (low..=high).step_by(step) {
            let new = &self.mono[at - self.dropped..][..self.fade];
            let (mut same, mut energy) = (0f32, 1f32);
            for (a, b) in old.iter().step_by(step).zip(new.iter().step_by(step)) {
                same += a * b;
                energy += b * b;
            }
            let score = same / energy.sqrt();
            if score > best.0 {
                best = (score, at);
            }
        }
        best.1
    }
}

/// Works out which moment of the recording belongs at each moment of the output.
struct Pace {
    speed: f64,
    words: f64,
    /// How much more time quick changes get. 0 squeezes everything equally.
    favor: f32,
    step: usize,
    fft: Fft,
    /// The edges of the bands, in steps of the FFT.
    edges: Vec<usize>,
    /// Steps looked at so far. What's kept of each step starts at step `first`.
    looked: usize,
    first: usize,
    bands: VecDeque<[f32; BANDS]>,
    loudest: VecDeque<f32>,
    changes: VecDeque<f32>,
    weights: VecDeque<f32>,
    quiet: VecDeque<bool>,
    voice: f32,
    /// Output frames that the words so far should have taken, with the pauses as they turned out.
    due: f64,
    /// Output frames that pauses still have to make up for, at most, and what was let go beyond that.
    most_owed: f64,
    forgiven: f64,
    /// Output frames at which each step of the input starts, from step `mapped_from` on.
    map: VecDeque<f64>,
    mapped_from: usize,
}

impl Pace {
    fn new(rate: usize, speed: f64, words: f64) -> Self {
        let fft = Fft::new((rate as f64 * 0.020) as usize);
        let bin = |hz: f64| (hz * fft.size as f64 / rate as f64) as usize;
        let edges = (0..=BANDS)
            .map(|i| bin(LOWEST_HZ * (HIGHEST_HZ / LOWEST_HZ).powf(i as f64 / BANDS as f64)).min(fft.size / 2 - 1))
            .collect();
        Pace {
            speed,
            words,
            favor: ((words - 1.0) * 0.5).clamp(0.0, 0.5) as f32,
            step: ((rate as f64 * STEP_SECS) as usize).max(1),
            fft,
            edges,
            looked: 0,
            first: 0,
            bands: VecDeque::new(),
            loudest: VecDeque::new(),
            changes: VecDeque::new(),
            weights: VecDeque::new(),
            quiet: VecDeque::new(),
            voice: f32::MIN,
            due: 0.0,
            most_owed: rate as f64 * MOST_OWED_SECS,
            forgiven: 0.0,
            map: VecDeque::from([0.0]),
            mapped_from: 0,
        }
    }

    /// The input frame that belongs at an output frame, if it's known yet.
    fn at(&self, output: usize) -> Option<usize> {
        if self.favor == 0.0 {
            return Some((output as f64 * self.speed).round() as usize);
        }
        let after = self.map.partition_point(|&o| o <= output as f64);
        let (from, to) = (*self.map.get(after.checked_sub(1)?)?, *self.map.get(after)?);
        let part = (output as f64 - from) / (to - from);
        Some((((self.mapped_from + after - 1) as f64 + part) * self.step as f64) as usize)
    }

    /// The first input frame that still has to be looked at.
    fn looks_from(&self) -> usize {
        if self.favor == 0.0 { usize::MAX } else { (self.looked * self.step).saturating_sub(self.fft.window.len()) }
    }

    /// Looks at the sound that came in. `sound` starts at input frame `from`.
    fn update(&mut self, sound: &[f32], from: usize, last: bool) {
        if self.favor == 0.0 {
            return;
        }
        let half = self.fft.window.len() / 2;
        while self.looked * self.step + half < from + sound.len() {
            let middle = self.looked * self.step;
            let bands = self.fft.bands(|i| sound.get((middle + i).wrapping_sub(half + from)).copied().unwrap_or(0.0), &self.edges);
            let loudest = bands.iter().copied().fold(f32::MIN, f32::max);
            self.voice = loudest.max(self.voice - VOICE_FADE_DB);
            self.quiet.push_back(loudest < self.voice - PAUSE_DB);
            self.loudest.push_back(loudest);
            self.bands.push_back(bands);
            self.looked += 1;
        }
        // Each of these needs to see some steps ahead of the one before it, unless the book ends there.
        let ready = |ahead: usize| if last { self.looked } else { self.looked.saturating_sub(ahead) };
        let (changes, weights, map) = (ready(AROUND + NEAR), ready(2 * AROUND + NEAR), ready(3 * AROUND + NEAR));
        while self.first + self.changes.len() < changes {
            let i = self.changes.len();
            let floor = around(&self.loudest, i, AROUND).copied().fold(f32::MIN, f32::max) - SILENCE_DB;
            let change = (i.saturating_sub(1)..=i + 1).map(|j| self.change(j, floor)).sum::<f32>() / 3.0;
            self.changes.push_back(change);
        }
        while self.first + self.weights.len() < weights {
            let i = self.weights.len();
            let usual = mean(around(&self.changes, i, AROUND)) + 0.001;
            self.weights.push_back(1.0 + self.favor * (self.changes[i] / usual - 1.0).clamp(-1.0, 2.0));
        }
        while self.mapped_from + self.map.len() <= map {
            let step = self.mapped_from + self.map.len() - 1;
            let i = step - self.first;
            let start = self.map[self.map.len() - 1];
            let length = self.step as f64 / self.words;
            if self.words < self.speed && around(&self.quiet, i, PAUSE_EDGE).all(|&q| q) {
                let owed = start + length - ((step + 1) * self.step) as f64 / self.speed - self.forgiven;
                let shorter = (length - owed.max(0.0)).max(length * SHORTEST_PAUSE);
                self.due += shorter;
                self.map.push_back(start + shorter);
                continue;
            }
            let share = (self.weights[i] / mean(around(&self.weights, i, AROUND))) as f64;
            // Whatever it's ahead or behind is made up over the next second.
            let behind = self.due - start;
            self.due += length;
            self.map.push_back(start + (length * share + behind * STEP_SECS).max(length * 0.2));
            let owed = self.due - ((step + 1) * self.step) as f64 / self.speed - self.forgiven;
            self.forgiven += (owed - self.most_owed).max(0.0);
        }
    }

    /// How different the sound is just after a step from just before it.
    fn change(&self, i: usize, floor: f32) -> f32 {
        let (Some(before), Some(after)) = (i.checked_sub(1).and_then(|b| self.bands.get(b)), self.bands.get(i + 1)) else { return 0.0 };
        let sum: f32 = before.iter().zip(after).map(|(a, b)| (a.max(floor) - b.max(floor)).powi(2)).sum();
        (sum / BANDS as f32).sqrt()
    }

    /// Drops what's no longer needed after everything before an output frame was made.
    fn forget(&mut self, output: usize) {
        while self.map.len() > 2 && self.map[1] <= output as f64 {
            self.map.pop_front();
            self.mapped_from += 1;
        }
        let needed = (self.mapped_from + self.map.len()).saturating_sub(AROUND + NEAR + 2);
        while self.first < needed && self.weights.len() > 1 {
            self.bands.pop_front();
            self.loudest.pop_front();
            self.changes.pop_front();
            self.weights.pop_front();
            self.quiet.pop_front();
            self.first += 1;
        }
    }
}

fn around<T>(of: &VecDeque<T>, i: usize, reach: usize) -> std::collections::vec_deque::Iter<'_, T> {
    of.range(i.saturating_sub(reach)..(i + reach + 1).min(of.len()))
}

fn mean<'a>(of: impl ExactSizeIterator<Item = &'a f32>) -> f32 {
    let n = of.len().max(1) as f32;
    of.sum::<f32>() / n
}

/// How loud a short stretch of sound is, from low to high.
struct Fft {
    size: usize,
    window: Vec<f32>,
    turns: Vec<(f32, f32)>,
    work: Vec<(f32, f32)>,
}

impl Fft {
    fn new(window: usize) -> Self {
        let window = window.max(16);
        let size = window.next_power_of_two();
        Fft {
            size,
            window: (0..window).map(|i| 0.5 - 0.5 * (2.0 * PI * (i as f32 + 0.5) / window as f32).cos()).collect(),
            turns: (0..size / 2).map(|i| (2.0 * PI * i as f32 / size as f32).sin_cos()).map(|(s, c)| (c, -s)).collect(),
            work: Vec::new(),
        }
    }

    /// Decibels in each band, with the highs lifted as voices have less of them.
    fn bands(&mut self, sound: impl Fn(usize) -> f32, edges: &[usize]) -> [f32; BANDS] {
        let bits = self.size.trailing_zeros();
        self.work.clear();
        self.work.resize(self.size, (0.0, 0.0));
        for (i, w) in self.window.iter().enumerate() {
            let lifted = if i == 0 { 0.0 } else { sound(i) - 0.95 * sound(i - 1) };
            self.work[i.reverse_bits() >> (usize::BITS - bits)] = (lifted / 32768.0 * w, 0.0);
        }
        let mut half = 1;
        while half < self.size {
            for block in self.work.chunks_exact_mut(half * 2) {
                let (left, right) = block.split_at_mut(half);
                for (i, (a, b)) in left.iter_mut().zip(right).enumerate() {
                    let (c, s) = self.turns[i * (self.size / 2 / half)];
                    let t = (b.0 * c - b.1 * s, b.0 * s + b.1 * c);
                    (*a, *b) = ((a.0 + t.0, a.1 + t.1), (a.0 - t.0, a.1 - t.1));
                }
            }
            half *= 2;
        }
        std::array::from_fn(|i| {
            let power: f32 = self.work[edges[i]..=edges[i + 1]].iter().map(|x| x.0 * x.0 + x.1 * x.1).sum();
            10.0 * (power + 1e-6).log10()
        })
    }
}

/// [`Stretch`] for the app's player, taking and giving 16-bit little-endian sound.
#[derive(uniffi::Object)]
pub struct SpeechStretch(Mutex<Stretch>);

#[uniffi::export]
impl SpeechStretch {
    /// `words` is the speed of the words. When it's below `speed`, shorter pauses make up for it.
    #[uniffi::constructor]
    pub fn new(sample_rate: u32, channels: u32, speed: f32, words: f32) -> Self {
        SpeechStretch(Mutex::new(Stretch::new(sample_rate as usize, channels.max(1) as usize, speed as f64, words as f64)))
    }

    /// Takes the next sound and gives what's ready to play, which can be nothing yet.
    pub fn push(&self, sound: Vec<u8>) -> Vec<u8> {
        let samples: Vec<i16> = sound.chunks_exact(2).map(|b| i16::from_le_bytes([b[0], b[1]])).collect();
        let mut stretch = self.0.lock().unwrap();
        stretch.push(&samples);
        to_bytes(stretch.take())
    }

    /// Gives the rest, once all sound was pushed.
    pub fn finish(&self) -> Vec<u8> {
        let mut stretch = self.0.lock().unwrap();
        stretch.finish();
        to_bytes(stretch.take())
    }

    /// How many frames of the recording were played with the sound given so far.
    pub fn consumed_frames(&self) -> u64 {
        self.0.lock().unwrap().consumed() as u64
    }
}

fn to_bytes(samples: Vec<i16>) -> Vec<u8> {
    samples.into_iter().flat_map(i16::to_le_bytes).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    const RATE: usize = 44_100;

    fn stretch(sound: &[i16], channels: usize, speed: f64, chunk: usize) -> Vec<i16> {
        let mut s = Stretch::new(RATE, channels, speed, speed);
        for part in sound.chunks(chunk * channels) {
            s.push(part);
        }
        s.finish();
        assert_eq!(s.consumed(), sound.len() / channels);
        s.take()
    }

    /// Something like speech: tones of 120 Hz that come and go, with hiss in between.
    fn babble(secs: usize) -> Vec<i16> {
        let mut noise = 1u32;
        (0..secs * RATE)
            .map(|i| {
                noise = noise.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                let hiss = (noise >> 20) as f32 - 2048.0;
                let tone = 9000.0 * (2.0 * PI * 120.0 * (i % RATE) as f32 / RATE as f32).sin();
                (if (i / 4000) % 3 == 0 { hiss } else { tone }) as i16
            })
            .collect()
    }

    #[test]
    fn lasts_as_long_as_the_speed_says() {
        let sound = babble(10);
        for speed in [0.5, 0.75, 1.25, 1.5, 2.0, 3.0, 4.0] {
            let secs = stretch(&sound, 1, speed, 1000).len() as f64 / RATE as f64;
            assert!((secs - 10.0 / speed).abs() < 0.05, "{speed}x took {secs} s");
        }
    }

    #[test]
    fn keeps_the_pitch_and_the_volume() {
        let tone: Vec<i16> = (0..5 * RATE).map(|i| (10_000.0 * (2.0 * PI * 200.0 * (i % RATE) as f32 / RATE as f32).sin()) as i16).collect();
        for speed in [0.7, 1.5, 3.0] {
            let out = stretch(&tone, 1, speed, 4096);
            let middle = &out[out.len() / 4..out.len() / 4 * 3];
            let rises = middle.windows(2).filter(|w| w[0] < 0 && w[1] >= 0).count() as f64;
            let hz = rises * RATE as f64 / middle.len() as f64;
            assert!((hz - 200.0).abs() < 4.0, "{speed}x sounds at {hz} Hz");
            let loudness = (middle.iter().map(|&s| (s as f64).powi(2)).sum::<f64>() / middle.len() as f64).sqrt();
            assert!((loudness - 7071.0).abs() < 200.0, "{speed}x is {loudness} loud");
        }
    }

    #[test]
    fn same_sound_however_it_arrives() {
        let sound = babble(4);
        assert!(stretch(&sound, 1, 3.0, 777) == stretch(&sound, 1, 3.0, sound.len()));
    }

    #[test]
    fn keeps_channels_apart() {
        let stereo: Vec<i16> = babble(3).into_iter().flat_map(|s| [s, 0]).collect();
        let out = stretch(&stereo, 2, 2.5, 1000);
        assert!(out.chunks_exact(2).all(|f| f[1] == 0) && out.iter().any(|&s| s != 0));
    }

    #[test]
    fn copes_with_very_little() {
        for frames in [0, 1, 100, 3000] {
            for speed in [0.5, 1.5, 4.0] {
                let secs = stretch(&vec![500; frames], 1, speed, 64).len() as f64 / RATE as f64;
                assert!((secs - frames as f64 / RATE as f64 / speed).abs() < 0.05);
            }
        }
    }

    #[test]
    fn gives_quick_changes_more_time() {
        // A steady tone with a short burst of hiss in it.
        let mut sound: Vec<i16> = (0..4 * RATE).map(|i| (8000.0 * (2.0 * PI * 150.0 * (i % RATE) as f32 / RATE as f32).sin()) as i16).collect();
        sound[2 * RATE..2 * RATE + 2000].copy_from_slice(&babble(1)[..2000]);
        let mut pace = Pace::new(RATE, 3.0, 3.0);
        pace.update(&sound.iter().map(|&s| s as f32).collect::<Vec<_>>(), 0, true);
        let took = |step: usize| pace.map[step + 5] - pace.map[step];
        assert!(took(200) > 1.3 * took(130), "{} and {}", took(200), took(130));
    }

    #[test]
    fn ends_where_the_next_sound_goes_on() {
        let sound = babble(6);
        for speed in [2.5, 3.0, 4.0] {
            for frames in [10, 700, 100_000, 101_234, 200_001] {
                let out = stretch(&sound[..frames], 1, speed, 4096);
                assert_eq!(out[out.len() - 80.min(frames)..], sound[frames - 80.min(frames)..frames], "{frames} at {speed}x");
            }
        }
    }

    /// `voiced` and `silent` seconds in turn, played at 3x with the words at 2.5x.
    fn with_pauses(voiced: f64, silent: f64) -> (f64, f64) {
        let turn = ((voiced + silent) * RATE as f64) as usize;
        let mut sound = babble(60);
        for (i, s) in sound.iter_mut().enumerate() {
            if i % turn >= (voiced * RATE as f64) as usize {
                *s /= 500;
            }
        }
        let mut s = Stretch::new(RATE, 1, 3.0, 2.5);
        s.push(&sound);
        s.finish();
        let out = s.take();
        let loud = out.chunks(441).filter(|c| c.iter().any(|s| s.abs() > 200)).count() as f64 * 441.0;
        let speed = sound.len() as f64 / out.len() as f64;
        (speed, 60.0 * voiced / (voiced + silent) / (loud / RATE as f64))
    }

    #[test]
    fn shorter_pauses_make_up_for_slower_words() {
        let (speed, words) = with_pauses(2.0, 1.0);
        assert!((speed - 3.0).abs() < 0.08 && (words - 2.5).abs() < 0.12, "{speed}, words {words}");
        // Too few pauses to get there: they're shortened, but not to nothing.
        let (speed, words) = with_pauses(4.0, 0.5);
        assert!(speed > 2.6 && speed < 2.95 && (words - 2.5).abs() < 0.12, "{speed}, words {words}");
    }

    #[test]
    fn keeps_little_in_memory() {
        let mut s = Stretch::new(RATE, 1, 3.0, 2.5);
        for part in babble(60).chunks(4096) {
            s.push(part);
            s.take();
            assert!(s.mono.len() < 4 * RATE && s.pace.bands.len() < 600 && s.pace.map.len() < 600);
        }
    }
}
