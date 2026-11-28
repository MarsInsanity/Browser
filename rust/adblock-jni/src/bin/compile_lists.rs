//! Compiles filter lists into a serialized engine (`.dat`) at build time so the app can load
//! a ready-made blocker instantly on first launch.
//!
//! usage: compile_lists <out.dat> <list.txt>... [--resources resources.json] [--bench]

use std::time::Instant;

fn main() {
    let mut args = std::env::args().skip(1);
    let out = args.next().expect("output path");
    let mut lists = Vec::new();
    let mut resources = None;
    let mut bench = false;
    while let Some(a) = args.next() {
        match a.as_str() {
            "--resources" => resources = args.next(),
            "--bench" => bench = true,
            _ => lists.push(a),
        }
    }
    let texts: Vec<String> = lists
        .iter()
        .filter_map(|p| {
            let (trusted, path) = match p.strip_prefix('+') { Some(rest) => (true, rest), None => (false, p.as_str()) };
            std::fs::read_to_string(path)
                .map(|t| if trusted { format!("{}\n{t}", strata_adblock::core::TRUSTED_MARKER) } else { t })
                .map_err(|e| eprintln!("skip {path}: {e}"))
                .ok()
        })
        .collect();
    let t = Instant::now();
    let mut engine = strata_adblock::core::build_engine(texts);
    eprintln!("built engine from {} lists in {:?}", lists.len(), t.elapsed());
    let bytes = engine.serialize();
    std::fs::write(&out, &bytes).expect("write output");
    eprintln!("wrote {} ({} KiB)", out, bytes.len() / 1024);

    if bench {
        let t = Instant::now();
        let mut e2 = adblock::Engine::default();
        e2.deserialize(&bytes).expect("deserialize");
        eprintln!("deserialize: {:?}", t.elapsed());
        if let Some(r) = &resources {
            let json = std::fs::read_to_string(r).expect("resources");
            let res: Vec<adblock::resources::Resource> = serde_json::from_str(&json).expect("parse resources");
            let t = Instant::now();
            engine.use_resources(res);
            eprintln!("resources loaded in {:?}", t.elapsed());
        }
        let urls = [
            ("https://securepubads.g.doubleclick.net/tag/js/gpt.js", "https://www.theverge.com/", "script"),
            ("https://www.google-analytics.com/analytics.js", "https://example.com/", "script"),
            ("https://www.theverge.com/static/main.js", "https://www.theverge.com/", "script"),
            ("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "https://news.ycombinator.com/", "script"),
            ("https://cdn.jsdelivr.net/npm/react@18/index.js", "https://example.com/", "script"),
        ];
        let t = Instant::now();
        let n = 20000;
        for i in 0..n {
            let (u, s, k) = urls[i % urls.len()];
            std::hint::black_box(strata_adblock::core::match_request(&engine, u, s, k));
        }
        eprintln!("avg match: {:?}", t.elapsed() / n as u32);
        for (u, s, k) in urls {
            eprintln!("{:?}  {u}", strata_adblock::core::match_request(&engine, u, s, k));
        }
        let t = Instant::now();
        let c = engine.url_cosmetic_resources("https://www.youtube.com/watch?v=x");
        eprintln!("cosmetic youtube: {} selectors, script {} bytes in {:?}", c.hide_selectors.len(), c.injected_script.len(), t.elapsed());
    }
}
