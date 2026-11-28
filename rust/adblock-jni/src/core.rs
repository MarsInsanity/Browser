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
