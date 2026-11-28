//! Shows what the engine does for page URLs with the bundled lists (Balanced level), to debug
//! sites where blocking misses.
//!
//! usage: cargo run --release --example inspect -- <filters dir> <page url>... [--request <url> <source> <type>]...

use adblock::resources::Resource;
use strata_adblock::core::{build_engine, match_request, TRUSTED_MARKER};

const LISTS: &[(&str, bool)] = &[
    ("easylist", false),
    ("easyprivacy", false),
    ("ubo-filters", true),
    ("ubo-quick-fixes", true),
    ("ubo-unbreak", true),
    ("brave-unbreak", false),
    ("ubo-privacy", true),
    ("ubo-badware", true),
];

fn main() {
    let mut args = std::env::args().skip(1);
    let dir = args.next().expect("filters dir");
    let rest: Vec<String> = args.collect();
    let texts = LISTS.iter().filter_map(|(id, trusted)| {
        let t = std::fs::read_to_string(format!("{dir}/{id}.txt")).ok()?;
        Some(if *trusted { format!("{TRUSTED_MARKER}\n{t}") } else { t })
    });
    let mut engine = build_engine(texts);
    let resources: Vec<Resource> =
        serde_json::from_str(&std::fs::read_to_string(format!("{dir}/resources.json")).expect("resources.json")).expect("parse resources");
    println!("resources: {}", resources.len());
    engine.use_resources(resources);

    let mut i = 0;
    while i < rest.len() {
        if rest[i] == "--request" {
            let (url, source, kind) = (&rest[i + 1], &rest[i + 2], &rest[i + 3]);
            println!("request {url} from {source} ({kind}): {:?}", match_request(&engine, url, source, kind));
            i += 4;
            continue;
        }
        let url = &rest[i];
        let res = strata_adblock::core::url_cosmetic_resources(&engine, url);
        println!("\n== {url}");
        println!("hide selectors: {}, procedural: {}, exceptions: {}, generichide: {}", res.hide_selectors.len(), res.procedural_actions.len(), res.exceptions.len(), res.generichide);
        let mut hide: Vec<_> = res.hide_selectors.iter().collect();
        hide.sort();
        for s in hide.iter().take(60) {
            println!("  hide {s}");
        }
        for p in res.procedural_actions.iter().take(20) {
            println!("  procedural {p}");
        }
        println!("injected script: {} bytes", res.injected_script.len());
        let names: Vec<&str> = res
            .injected_script
            .match_indices("function ")
            .filter_map(|(at, _)| res.injected_script[at + 9..].split(['(', ' ']).next())
            .filter(|n| !n.is_empty())
            .collect();
        let mut uniq = names.clone();
        uniq.sort();
        uniq.dedup();
        println!("  functions: {}", uniq.join(", "));
        // The calls made at the end of each scriptlet wrapper, e.g. jsonPrune("...").
        for line in res.injected_script.lines().filter(|l| l.contains("try {") || l.contains("})(")).take(40) {
            let l = line.trim();
            println!("  call {}", &l[..l.len().min(220)]);
        }
        if let Ok(path) = std::env::var("DUMP_SCRIPT") {
            std::fs::write(format!("{path}.{i}.js"), &res.injected_script).ok();
        }
        i += 1;
    }
}
