//! Takes private details out of logs, so that a bug report can be sent to someone.

use crate::library::{BookLibrary, LibraryError};
use regex_lite::{Captures, Regex};
use std::sync::OnceLock;

/// Shorter names turn up inside ordinary words of a log.
const SHORTEST_NAME: usize = 4;

/// What to look for, and what to put in its place. The order matters: addresses go first, since the
/// later ones would only take parts of them.
const RULES: &[(&str, &str)] = &[
    // The app a file came from says a lot about a problem, and nothing about the person.
    (r#"(?i)\bcontent://([\w.-]+)[^\s"<>]*"#, "content://$1/[file]"),
    (r#"(?i)\bfile:/[^\s"<>]*"#, "[file]"),
    (r#"(?i)\b(https?|wss?|talewind)://[^\s"<>]*"#, "$1://[address]"),
    // Names of files can have spaces and quotes, so everything goes up to the reason that follows.
    (r#"/(?:storage|sdcard|mnt|data/media)/[^\n"]*?(: |"|\n|$)"#, "[file]$1"),
    (r#"(?i)[\w.+-]+(?:@|%40)[\w-]+(?:\.[\w-]+)*\.[a-z]{2,}"#, "[email]"),
    (
        r#"(?i)([\w-]*(?:authorization|token|secret|password|passwd|cookie|api[_-]?key|client-id))(["']?\s*[:=]\s*["']?)(?:(?:bearer|basic)\s+)?[^\s"',;&\[]+"#,
        "$1$2[hidden]",
    ),
    (r#"(?i)\b(bearer|basic)\s+[\w.~+/=-]{12,}"#, "$1 [hidden]"),
    (r#"(?i)\b(resolve host|connect to|connecting to|hostname|failed to lookup)(:?\s+["'/]*)[\w-]+(?:\.[\w-]+)*(?:/[\da-f.:]+)?"#, "$1$2[address]"),
    (r"\b\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}\b", "[address]"),
    (r"(?i)\b(?:[\da-f]{1,4}:){4,7}[\da-f]{1,4}\b|\b(?:[\da-f]{1,4}:)+:(?:[\da-f]{1,4}:?)+\b", "[address]"),
];

fn rules() -> &'static [(Regex, &'static str)] {
    static RULES_READY: OnceLock<Vec<(Regex, &'static str)>> = OnceLock::new();
    RULES_READY.get_or_init(|| RULES.iter().map(|(find, put)| (Regex::new(find).expect("a valid rule"), *put)).collect())
}

/// Keys, tokens and ids are long and mix letters with digits. Names in code rarely do both.
fn hide_codes(text: &str) -> String {
    static LONG: OnceLock<Regex> = OnceLock::new();
    let long = LONG.get_or_init(|| Regex::new(r"[A-Za-z0-9_+-]{24,}").expect("a valid rule"));
    long.replace_all(text, |c: &Captures| {
        let word = &c[0];
        let digits = word.bytes().filter(u8::is_ascii_digit).count();
        if digits >= 3 && word.bytes().any(|b| b.is_ascii_alphabetic()) { "[code]".to_string() } else { word.to_string() }
    })
    .into_owned()
}

/// Replaces `name` where it stands by itself, not inside a longer word.
fn hide_name(text: &str, name: &str, put: &str) -> String {
    let mut out = String::new();
    let mut rest = 0;
    for (at, _) in text.match_indices(name) {
        let end = at + name.len();
        let inside = |neighbor: Option<char>, edge: Option<char>| {
            neighbor.is_some_and(char::is_alphanumeric) && edge.is_some_and(char::is_alphanumeric)
        };
        if inside(text[..at].chars().next_back(), name.chars().next()) || inside(text[end..].chars().next(), name.chars().next_back()) {
            continue;
        }
        out.push_str(&text[rest..at]);
        out.push_str(put);
        rest = end;
    }
    out.push_str(&text[rest..]);
    out
}

fn scrub(text: &str, secrets: &[String], names: &[String]) -> String {
    let mut text = text.to_string();
    let mut secrets: Vec<&String> = secrets.iter().filter(|s| !s.trim().is_empty()).collect();
    secrets.sort_by_key(|s| std::cmp::Reverse(s.len()));
    for s in secrets {
        // A short one, such as the user name "al", would take pieces out of other words.
        text = if s.chars().count() < 8 { hide_name(&text, s, "[hidden]") } else { text.replace(s.as_str(), "[hidden]") };
    }
    for (find, put) in rules() {
        text = find.replace_all(&text, *put).into_owned();
    }
    text = hide_codes(&text);
    for name in names {
        if text.contains(name.as_str()) {
            text = hide_name(&text, name, "[name]");
        }
    }
    text
}

#[uniffi::export]
impl BookLibrary {
    /// `text` without web addresses, file names, e-mail addresses, sign-in codes, and the names of
    /// the books, authors and folders in the library. `secrets` are more things to take out, such as
    /// the servers' names. It can't know everything, so the person still gets to see the result.
    pub fn scrub(&self, text: String, secrets: Vec<String>) -> Result<String, LibraryError> {
        let names = {
            let c = self.conn();
            let mut q = c.prepare(
                "SELECT title FROM books UNION SELECT author FROM books WHERE author IS NOT NULL
                 UNION SELECT name FROM folders UNION SELECT name FROM linked_folders
                 UNION SELECT title FROM book_files UNION SELECT name FROM book_pdfs UNION SELECT name FROM book_cues UNION SELECT name FROM book_ebooks
                 UNION SELECT title FROM hardcover_links UNION SELECT author FROM hardcover_links WHERE author IS NOT NULL
                 UNION SELECT title FROM podcasts UNION SELECT author FROM podcasts WHERE author IS NOT NULL UNION SELECT title FROM episodes",
            )?;
            let mut names = q.query_map([], |r| r.get::<_, String>(0))?.collect::<Result<Vec<_>, _>>()?;
            names.retain(|n| n.trim().chars().count() >= SHORTEST_NAME);
            // "Dune Messiah" before "Dune".
            names.sort_by_key(|n| std::cmp::Reverse(n.len()));
            names
        };
        Ok(scrub(&text, &secrets, &names))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn clean(text: &str) -> String {
        scrub(text, &[], &[])
    }

    #[test]
    fn hides_addresses() {
        assert_eq!(clean("GET https://abs.example.com:443/api/items/li_1?token=abc failed"), "GET https://[address] failed");
        assert_eq!(clean("Unable to resolve host \"abs.example.com\": No address"), "Unable to resolve host \"[address]\": No address");
        assert_eq!(clean("failed to connect to nas.local/192.168.1.20 (port 13378) after 10000ms"), "failed to connect to [address] (port 13378) after 10000ms");
        assert_eq!(clean("Failed to connect to /192.168.1.20:13378"), "Failed to connect to /[address]:13378");
        assert_eq!(clean("from fe80::1c2a:3bff:fe4d:5e6f now"), "from [address] now");
        assert_eq!(clean("to 2001:db8:0:0:1:0:0:1 now"), "to [address] now");
        assert_eq!(clean("account jo.doe+x@mail.example.co.uk ok"), "account [email] ok");
    }

    #[test]
    fn hides_files_but_not_the_app_they_came_from() {
        assert_eq!(
            clean("Cut off content://com.pcloud.pcloud.documents/tree/jo%40mail.com/document/Dune.m4b!"),
            "Cut off content://com.pcloud.pcloud.documents/[file]"
        );
        assert_eq!(
            clean("java.io.FileNotFoundException: /storage/emulated/0/Audio books/Ender's Game (1985).m4b: open failed: ENOENT"),
            "java.io.FileNotFoundException: [file]: open failed: ENOENT"
        );
        assert_eq!(clean("file:///sdcard/a%20b.mp3 x"), "[file] x");
        assert_eq!(clean("at /sdcard/My book.mp3\nnext"), "at [file]\nnext");
    }

    #[test]
    fn hides_sign_ins() {
        assert_eq!(clean("Authorization: Bearer abc.def-123"), "Authorization: [hidden]");
        assert_eq!(clean("{\"refreshToken\":\"r1\",\"x\":1}"), "{\"refreshToken\":\"[hidden]\",\"x\":1}");
        assert_eq!(clean("CF-Access-Client-Secret=s3cret, next"), "CF-Access-Client-Secret=[hidden], next");
        assert_eq!(clean("X-Plex-Token: yz12"), "X-Plex-Token: [hidden]");
        assert_eq!(clean("sent eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9 off"), "sent [code] off");
        assert_eq!(scrub("user al at home, also Bookshelf", &["al".into(), "Bookshelf".into()], &[]), "user [hidden] at home, also [hidden]");
    }

    #[test]
    fn keeps_what_explains_the_problem() {
        for line in [
            "12-23 23:41:16.123  4321  4350 W Talewind: Download of book 12 stopped at 37%",
            "    at app.talewind.PlayerViewModel$play$2.invokeSuspend(PlayerViewModel.kt:228)",
            "androidx.media3.exoplayer.ExoPlaybackException: Source error",
            "  native: #00 pc 000000000009e2d8  /apex/com.android.runtime/lib64/bionic/libc.so (syscall+24)",
            "    at androidx.compose.ui.platform.AndroidComposeViewAccessibilityDelegateCompat.boundsUpdatesEventLoop",
            "ServerException$Unreachable: HTTP 503 after 2,000 ms",
        ] {
            assert_eq!(clean(line), line);
        }
    }

    #[test]
    fn hides_what_is_in_the_library() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        l.add_book("Dune".into(), Some("Frank Herbert".into()), "content:a".into(), 5.0).unwrap();
        l.add_book("Dune Messiah".into(), None, "content:b".into(), 5.0).unwrap();
        l.add_book("It".into(), None, "content:c".into(), 5.0).unwrap();
        l.create_folder("Çocuklar".into(), None).unwrap();
        assert_eq!(
            l.scrub("Downloading Dune Messiah, “Dune” by Frank Herbert in Çocuklar. It failed. Dunes stay.".into(), vec![]).unwrap(),
            "Downloading [name], “[name]” by [name] in [name]. It failed. Dunes stay."
        );
    }

    #[test]
    fn hides_names_from_pdfs_cue_files_and_hardcover() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let id = l.add_book("Dune".into(), None, "content:a".into(), 5.0).unwrap().id;
        l.conn()
            .execute_batch(&format!(
                "INSERT INTO book_pdfs (book_id, uri, name) VALUES ({id}, 'u', 'Family maps.pdf');
                 INSERT INTO book_cues (book_id, name, marks, kind) VALUES ({id}, 'Disc one.cue', '[]', 1);
                 INSERT INTO hardcover_links (book_id, hardcover_id, title, author) VALUES ({id}, 1, 'Arrakis Rising', 'Jane Roe');"
            ))
            .unwrap();
        assert_eq!(
            l.scrub("Family maps.pdf, Disc one.cue, Arrakis Rising by Jane Roe".into(), vec![]).unwrap(),
            "[name], [name], [name] by [name]"
        );
    }
}
