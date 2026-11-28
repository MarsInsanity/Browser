//! Pure-Rust logic shared by the JNI layer and the unit tests.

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
        set.add_filter_list(text, opts);
    }
    Engine::new_with_filter_set(set)
}

pub fn match_request(engine: &Engine, url: &str, source: &str, kind: &str) -> Verdict {
    // Never filter non-network schemes or the page itself being reloaded as a subresource.
    if !(url.starts_with("http://") || url.starts_with("https://")) {
        return Verdict::Allow;
    }
    let source = if source.is_empty() { url } else { source };
    let Ok(request) = Request::new(url, source, kind, "get") else {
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
