//! Pure-Rust logic shared by the JNI layer and the unit tests.

use adblock::cosmetic_filter_cache::UrlSpecificResources;
use adblock::lists::{FilterSet, ParseOptions};
use adblock::request::Request;
use adblock::resources::PermissionMask;
use adblock::Engine;

#[derive(Debug, PartialEq, Eq)]
pub enum Verdict {
    Allow,
    Block,
    Redirect(String),
    Rewrite(String),
}

/// Lists whose text starts with this marker are trusted (uBO's own lists): they may use
/// scriptlets that require permission bit 0, such as `trusted-replace-xhr-response`.
pub const TRUSTED_MARKER: &str = "!#strata-trusted";

pub fn build_engine<I: IntoIterator<Item = String>>(lists: I) -> Engine {
    let mut set = FilterSet::new(false);
    for text in lists {
        let trusted = text.starts_with(TRUSTED_MARKER);
        let opts = ParseOptions {
            permissions: PermissionMask::from_bits(if trusted { 0b1 } else { 0 }),
            ..ParseOptions::default()
        };
        set.add_filter_list(protect_procedural_args(apply_conditions(text)), opts);
    }
    Engine::new_with_filter_set(set)
}

/// The cosmetic resources for a page, with procedural arguments as the lists wrote them.
/// `exceptions` stay as the engine keeps them: they only go back to `hidden_class_id_selectors`.
pub fn url_cosmetic_resources(engine: &Engine, url: &str) -> UrlSpecificResources {
    let mut res = engine.url_cosmetic_resources(url);
    res.hide_selectors = res.hide_selectors.into_iter().map(|s| restore_procedural_args(s, false)).collect();
    res.procedural_actions = res.procedural_actions.into_iter().map(|s| restore_procedural_args(s, true)).collect();
    res
}

/// Leaves out the parts of a list written for other blockers. uBO's lists wrap such rules in
/// `!#if <condition>` … `!#else` … `!#endif`, which adblock-rust reads as comments, so both sides
/// used to load. Conditions are read as uBO reads them (static-filtering-parser.js): one it can't
/// judge keeps both sides.
fn apply_conditions(text: String) -> String {
    if !text.contains("!#if") {
        return text;
    }
    let mut out = String::with_capacity(text.len());
    // One entry per open block: whether its current side applies (none: can't tell).
    let mut open: Vec<Option<bool>> = Vec::new();
    for line in text.split_inclusive('\n') {
        let (directive, rest) = match line.strip_prefix("!#") {
            Some(d) => d.split_at(d.find(|c: char| !c.is_ascii_alphanumeric()).unwrap_or(d.len())),
            None => ("", ""),
        };
        match directive {
            "if" => open.push(condition(rest)),
            "else" => {
                if let Some(side) = open.last_mut() {
                    *side = side.map(|applies| !applies);
                }
            }
            "endif" => {
                open.pop();
            }
            _ if open.contains(&Some(false)) => {}
            _ => out.push_str(line),
        }
    }
    out
}

/// A `!#if` condition: tokens joined by `&&` and `||`, read from left to right.
fn condition(expr: &str) -> Option<bool> {
    let expr = expr.trim();
    let expr = expr.strip_prefix('(').and_then(|e| e.strip_suffix(')')).unwrap_or(expr);
    let mut words = expr.split_whitespace();
    let mut result = condition_token(words.next()?)?;
    while let Some(op) = words.next() {
        let value = condition_token(words.next()?)?;
        result = match op {
            "&&" => result && value,
            "||" => result || value,
            _ => return None,
        };
    }
    Some(result)
}

/// What Strata is: uBO on Chromium, without the extension-only abilities (`cap_…`).
fn condition_token(token: &str) -> Option<bool> {
    let (not, name) = match token.strip_prefix('!') {
        Some(name) => (true, name),
        None => (false, token),
    };
    let holds = match name {
        "ext_ublock" | "env_chromium" | "adguard_ext_chromium" | "adguard_ext_opera" => true,
        // A tablet gets both the mobile and the desktop pages these rules are for.
        "env_mobile" => return None,
        "false" => false,
        _ if ["ext_", "env_", "cap_", "adguard"].iter().any(|p| name.starts_with(p)) => false,
        _ => return None,
    };
    Some(holds != not)
}

// adblock-rust (0.13.6) rebuilds a procedural operator's argument token by token through
// cssparser, which reads it as CSS: escapes and numbers are rewritten, so `/^Sponsored\s*$/`
// comes out as `/^Sponsoreds*$/`, `/\d+ ads/` as `/\d + ads/` and `\[0\]` as `[0]`. The arguments
// are text, regexes or XPath. Before a list is parsed, each ASCII character inside one becomes the
// private-use code point U+F0000 + that character, which cssparser takes as part of a plain
// identifier and writes back as it is; the results are turned back on the way out.
const ARG_SHIFT: u32 = 0xF0000;
const RAW_ARG_OPERATORS: [&str; 11] = [
    "has-text", "matches-attr", "matches-css", "matches-css-before", "matches-css-after", "matches-path",
    "min-text-length", "upward", "xpath", "-abp-contains", "contains",
];

fn protect_procedural_args(text: String) -> String {
    let mut out = String::new();
    let mut copied = 0;
    let mut at = 0;
    for line in text.split_inclusive('\n') {
        let start = at;
        at += line.len();
        let Some(sel) = cosmetic_selector_start(line) else { continue };
        let Some(protected) = protect_selector(&line[sel..]) else { continue };
        if out.is_empty() {
            out.reserve(text.len() + text.len() / 8);
        }
        out.push_str(&text[copied..start + sel]);
        out.push_str(&protected);
        copied = at;
    }
    if copied == 0 {
        return text;
    }
    out.push_str(&text[copied..]);
    out
}

/// Where the selector of a `##`, `#@#`, `#?#` or `#@?#` rule starts (adblock-rust splits a line
/// at its first `#`); none for network rules, comments and scriptlets.
fn cosmetic_selector_start(line: &str) -> Option<usize> {
    if !line.contains(':') || !line.contains('(') {
        return None;
    }
    let t = line.trim_start();
    if t.starts_with('!') || t.starts_with('|') || t.starts_with("@@") || t.starts_with('[') {
        return None;
    }
    let first = line.find('#')?;
    let second = first + 1 + line[first + 1..].find('#')?;
    if !matches!(&line[first + 1..second], "" | "@" | "?" | "@?") {
        return None;
    }
    let after = line[second + 1..].trim_start();
    if after.starts_with("+js(") || after.starts_with('^') {
        return None;
    }
    Some(second + 1)
}

/// The selector with the arguments of its procedural operators (nested ones too) protected, or
/// none when it has none.
fn protect_selector(sel: &str) -> Option<String> {
    let b = sel.as_bytes();
    let mut out: Option<String> = None;
    let mut copied = 0;
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'\\' => i += 2,
            b'"' | b'\'' => match skip_string(b, i) {
                Some(next) => i = next,
                None => break,
            },
            b':' => {
                let mut j = i + 1;
                while j < b.len() && (b[j].is_ascii_alphanumeric() || b[j] == b'-') {
                    j += 1;
                }
                let end = if j < b.len() && b[j] == b'(' && RAW_ARG_OPERATORS.contains(&&sel[i + 1..j]) {
                    arg_end(b, j + 1)
                } else {
                    None
                };
                match end {
                    Some(end) => {
                        let o = out.get_or_insert_with(|| String::with_capacity(sel.len() * 3));
                        o.push_str(&sel[copied..j + 1]);
                        o.extend(sel[j + 1..end].chars().map(|c| {
                            if c.is_ascii() { char::from_u32(ARG_SHIFT + c as u32).unwrap_or(c) } else { c }
                        }));
                        copied = end;
                        i = end;
                    }
                    None => i += 1,
                }
            }
            _ => i += 1,
        }
    }
    out.map(|mut o| {
        o.push_str(&sel[copied..]);
        o
    })
}

/// The index after the quoted string that starts at `i`.
fn skip_string(b: &[u8], i: usize) -> Option<usize> {
    let q = b[i];
    let mut j = i + 1;
    while j < b.len() {
        match b[j] {
            b'\\' => j += 2,
            c if c == q => return Some(j + 1),
            _ => j += 1,
        }
    }
    None
}

/// The index of the `)` that closes an argument starting at `start`, finding blocks, strings and
/// escapes as cssparser does.
fn arg_end(b: &[u8], start: usize) -> Option<usize> {
    let mut open = vec![b')'];
    let mut i = start;
    while i < b.len() {
        match b[i] {
            b'\\' => i += 1,
            b'"' | b'\'' => {
                i = skip_string(b, i)?;
                continue;
            }
            b'(' => open.push(b')'),
            b'[' => open.push(b']'),
            b'{' => open.push(b'}'),
            c @ (b')' | b']' | b'}') if open.last() == Some(&c) => {
                open.pop();
                if open.is_empty() {
                    return Some(i);
                }
            }
            _ => {}
        }
        i += 1;
    }
    None
}

/// Undoes `protect_procedural_args` in a selector, or inside the JSON strings of a procedural rule.
pub fn restore_procedural_args(s: String, json: bool) -> String {
    let shifted = |c: char| (ARG_SHIFT..ARG_SHIFT + 0x80).contains(&(c as u32));
    if !s.chars().any(shifted) {
        return s;
    }
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        if !shifted(c) {
            out.push(c);
            continue;
        }
        match char::from((c as u32 - ARG_SHIFT) as u8) {
            c @ ('"' | '\\') if json => {
                out.push('\\');
                out.push(c);
            }
            c if json && c.is_ascii_control() => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out
}

pub fn match_request(engine: &Engine, url: &str, source: &str, kind: &str) -> Verdict {
    // Never filter non-network schemes or the page itself being reloaded as a subresource.
    if !(url.starts_with("http://") || url.starts_with("https://")) {
        return Verdict::Allow;
    }
    let source = if source.is_empty() { url } else { source };
    // Since adblock 0.14 a source that isn't a web address (about:blank, data:, blob:) is an error;
    // match it as before, with no source domain (third-party), instead of letting it through.
    let Ok(request) = Request::new(url, source, kind, "get").or_else(|_| Request::new(url, "", kind, "get")) else {
        return Verdict::Allow;
    };
    let result = engine.check_network_request(&request);
    if result.should_block() {
        if let Some(redirect) = result.redirect {
            return Verdict::Redirect(redirect);
        }
        return Verdict::Block;
    }
    if let Some(rewritten) = result.rewritten_url {
        if rewritten != url {
            return Verdict::Rewrite(rewritten);
        }
    }
    Verdict::Allow
}

#[cfg(test)]
mod tests {
    use super::*;

    const LIST: &str = "\
||ads.example.com^
||tracker.test^$third-party
@@||ads.example.com/allowed.js
example.org##.banner-ad
##.generic-ad
||cdn.test/script.js$script,redirect=noopjs
$removeparam=utm_source
";

    fn engine() -> Engine {
        let mut e = build_engine(vec![LIST.to_string()]);
        let noop = adblock::resources::Resource {
            name: "noopjs".into(),
            aliases: vec!["noop.js".into()],
            kind: adblock::resources::ResourceType::Mime(
                adblock::resources::MimeType::ApplicationJavascript,
            ),
            content: "KGZ1bmN0aW9uKCl7fSkoKTs=".into(),
            dependencies: vec![],
            permission: Default::default(),
        };
        e.use_resources(vec![noop]);
        e
    }

    #[test]
    fn blocks_and_allows() {
        let e = engine();
        assert_eq!(
            match_request(&e, "https://ads.example.com/x.js", "https://news.test/", "script"),
            Verdict::Block
        );
        assert_eq!(
            match_request(&e, "https://ads.example.com/allowed.js", "https://news.test/", "script"),
            Verdict::Allow
        );
        assert_eq!(
            match_request(&e, "https://tracker.test/p", "https://tracker.test/", "image"),
            Verdict::Allow,
            "first-party should be allowed for $third-party rules"
        );
        assert_eq!(
            match_request(&e, "https://tracker.test/p", "https://news.test/", "image"),
            Verdict::Block
        );
        assert_eq!(
            match_request(&e, "data:text/plain,hi", "https://news.test/", "other"),
            Verdict::Allow
        );
    }

    #[test]
    fn requests_from_pages_without_a_web_address_are_still_matched() {
        // A pop-up written into about:blank, a data: or blob: page: no source domain, so third-party.
        let e = engine();
        for source in ["about:blank", "data:text/html,<p>hi", "blob:https://news.test/1234", "not a url"] {
            assert_eq!(
                match_request(&e, "https://ads.example.com/x.js", source, "script"),
                Verdict::Block,
                "from {source}"
            );
            assert_eq!(
                match_request(&e, "https://tracker.test/p", source, "image"),
                Verdict::Block,
                "$third-party from {source}"
            );
        }
    }

    #[test]
    fn pages_are_blocked_by_document_and_hostname_rules() {
        // The app matches every top-level navigation as a document (TabEngine.documentVerdict).
        // As in uBO's strict blocking, a bare `||host^` rule blocks the site's pages too.
        let e = build_engine(vec!["\
||ads.example.com^
||tracker.test^$third-party
||other.test^$script
||cdn.test/ads/
/zclkredirect?$document
||scam.test^$doc
||bad.test^$all
@@||scam.test/ok^$document
"
        .to_string()]);
        let doc = |u: &str| match_request(&e, u, u, "document");
        assert_eq!(doc("https://ads.example.com/"), Verdict::Block);
        assert_eq!(doc("https://tracker.test/"), Verdict::Allow, "a page is first-party to itself");
        assert_eq!(doc("https://other.test/"), Verdict::Allow);
        assert_eq!(doc("https://cdn.test/ads/page.html"), Verdict::Allow, "path rules only match subresources");
        assert_eq!(doc("https://ads.test/zclkredirect?x=1"), Verdict::Block);
        assert_eq!(doc("https://www.scam.test/win"), Verdict::Block);
        assert_eq!(doc("https://bad.test/"), Verdict::Block);
        assert_eq!(doc("https://scam.test/ok/"), Verdict::Allow);
        assert_eq!(
            match_request(&e, "https://ads.test/zclkredirect?x=1", "https://news.test/", "script"),
            Verdict::Allow,
            "$document rules never match subresources"
        );
    }

    #[test]
    fn redirects_to_resource() {
        let e = engine();
        match match_request(&e, "https://cdn.test/script.js", "https://news.test/", "script") {
            Verdict::Redirect(d) => assert!(d.starts_with("data:application/javascript;base64,")),
            other => panic!("expected redirect, got {other:?}"),
        }
    }

    #[test]
    fn removes_params() {
        let e = engine();
        match match_request(
            &e,
            "https://site.test/page?utm_source=x&id=1",
            "https://site.test/",
            "xmlhttprequest",
        ) {
            Verdict::Rewrite(u) => assert_eq!(u, "https://site.test/page?id=1"),
            other => panic!("expected rewrite, got {other:?}"),
        }
    }

    #[test]
    fn rules_written_for_other_blockers_are_left_out() {
        let e = build_engine(vec!["\
||always.test^
!#if env_firefox
||firefox.test^
!#else
||not-firefox.test^
!#endif
!#if !cap_html_filtering
||no-html-filtering.test^
!#if ext_ubol
||lite.test^
!#endif
||still-inside.test^
!#else
||html-filtering.test^
!#if env_chromium
||nested-in-a-dropped-part.test^
!#endif
!#endif
!#if env_mobile
||mobile.test^
!#else
||desktop.test^
!#endif
!#if env_chromium && !env_mv3
||chromium.test^
!#endif
!#if (env_safari || cap_something_new)
||safari.test^
!#endif
!#if a_condition_nobody_knows
||unknown.test^
!#endif
||after.test^
"
        .to_string()]);
        let blocked = |host: &str| {
            match_request(&e, &format!("https://{host}/x.js"), "https://news.test/", "script") == Verdict::Block
        };
        for host in ["always.test", "not-firefox.test", "no-html-filtering.test", "still-inside.test", "mobile.test", "desktop.test", "chromium.test", "unknown.test", "after.test"] {
            assert!(blocked(host), "{host} should be blocked");
        }
        for host in ["firefox.test", "lite.test", "html-filtering.test", "nested-in-a-dropped-part.test", "safari.test"] {
            assert!(!blocked(host), "{host} is for another blocker");
        }
    }

    #[test]
    fn procedural_filters_stay_out_of_css() {
        // uBO operators aren't CSS: emitted as plain selectors they void the rules they're grouped
        // with. With css-validation they become procedural actions and broken selectors are dropped.
        let e = build_engine(vec!["\
yt.test##.feed-item:has-text(Sponsored)
yt.test##.banner:upward(2)
yt.test##ytd-ad-slot-renderer
yt.test##.ok:has(> .ad)
yt.test##div[[broken
"
        .to_string()]);
        let res = e.url_cosmetic_resources("https://m.yt.test/watch");
        assert!(res.hide_selectors.contains("ytd-ad-slot-renderer"));
        assert!(res.hide_selectors.contains(".ok:has(> .ad)"));
        assert!(res.hide_selectors.iter().all(|s| !s.contains(":has-text") && !s.contains(":upward") && !s.contains("[[")), "{:?}", res.hide_selectors);
        assert_eq!(res.procedural_actions.len(), 2, "{:?}", res.procedural_actions);
    }

    #[test]
    fn procedural_arguments_keep_their_text() {
        // adblock-rust rewrites procedural arguments through cssparser; build_engine keeps them raw.
        let e = build_engine(vec![r#"
example.com##div:has-text(/^Sponsored\s*$/)
example.com##div.x:has-text(/\d+ ads/)
example.com##.z:matches-css-before(content: /Ad\b/)
example.com##a:matches-attr(href="/__cft__\[0\]=[-\w]{290,}/")
example.com##.n:has-text(/^0?1.50 "€"$/)
example.com##.cAWGu:has(a:has-text(/Similar\s+Sponsored/))
example.com##.u:upward(.foo\:bar)
example.com#?#.abp:-abp-contains(/\w+ promoted/)
example.com##.md\:hidden
example.com##.gone:has-text(/\bAd\b/)
example.com#@#.gone:has-text(/\bAd\b/)
"#
        .to_string()]);
        let res = url_cosmetic_resources(&e, "https://example.com/");
        let args: std::collections::HashSet<String> = res
            .procedural_actions
            .iter()
            .flat_map(|p| {
                let v: serde_json::Value = serde_json::from_str(p).expect("procedural JSON");
                v["selector"].as_array().unwrap().iter().map(|op| format!("{}={}", op["type"].as_str().unwrap(), op["arg"].as_str().unwrap())).collect::<Vec<_>>()
            })
            .collect();
        for want in [
            r"has-text=/^Sponsored\s*$/",
            r"has-text=/\d+ ads/",
            r"matches-css-before=content: /Ad\b/",
            r#"matches-attr=href="/__cft__\[0\]=[-\w]{290,}/""#,
            r#"has-text=/^0?1.50 "€"$/"#,
            r"upward=.foo\:bar",
            r"has-text=/\w+ promoted/",
        ] {
            assert!(args.contains(want), "{want} missing from {args:?}");
        }
        assert!(!args.iter().any(|a| a.contains(r"\bAd\b")), "the exception still applies: {args:?}");
        assert!(res.hide_selectors.contains(r".cAWGu:has(a:has-text(/Similar\s+Sponsored/))"), "{:?}", res.hide_selectors);
        assert!(res.hide_selectors.contains(r".md\:hidden"), "{:?}", res.hide_selectors);
        let untouched = "! a:has-text(\\d)\n||ads.test/x:has-text(\\d)$script\n/a:upward(\\d)/\nexample.com##+js(set, a:has-text(\\d), 1)\n";
        assert_eq!(protect_procedural_args(untouched.to_string()), untouched, "only cosmetic selectors change");
    }

    #[test]
    fn cosmetics_and_roundtrip() {
        let e = engine();
        let res = e.url_cosmetic_resources("https://example.org/a");
        assert!(res.hide_selectors.contains(".banner-ad"));
        let generic = e.hidden_class_id_selectors(["generic-ad"], [] as [&str; 0], &res.exceptions);
        assert_eq!(generic, vec![".generic-ad".to_string()]);

        let bytes = e.serialize();
        let mut restored = Engine::new_with_filter_set(FilterSet::new(false));
        restored.deserialize(&bytes).expect("deserialize");
        assert_eq!(
            match_request(&restored, "https://ads.example.com/x.js", "https://news.test/", "script"),
            Verdict::Block
        );
    }
}
