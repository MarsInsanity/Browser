//! JNI bridge between the Android app and Brave's `adblock-rust` engine.
//!
//! The Kotlin side (`app.strata.browser.adblock.AdblockNative`) owns engine handles as
//! opaque `long`s. Every entry point catches panics so a bad filter or URL can never take
//! the browser down, and the hot path (`nativeMatch`) allocates a Java string only when a
//! request is actually blocked, redirected or rewritten.

use std::collections::HashSet;
use std::panic::{catch_unwind, AssertUnwindSafe};

use adblock::lists::FilterSet;
use adblock::resources::Resource;
use adblock::Engine;
use jni::objects::{JByteArray, JClass, JObjectArray, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde::Serialize;

pub mod core;

const REQUEST_TYPES: [&str; 13] = [
    "other",          // 0
    "document",       // 1
    "subdocument",    // 2
    "stylesheet",     // 3
    "script",         // 4
    "image",          // 5
    "font",           // 6
    "media",          // 7
    "xmlhttprequest", // 8
    "websocket",      // 9
    "ping",           // 10
    "object",         // 11
    "csp_report",     // 12
];

fn guard<T>(default: T, f: impl FnOnce() -> T) -> T {
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(default)
}

unsafe fn engine_ref<'a>(handle: jlong) -> Option<&'a Engine> {
    if handle == 0 {
        None
    } else {
        Some(&*(handle as *const Engine))
    }
}

unsafe fn engine_mut<'a>(handle: jlong) -> Option<&'a mut Engine> {
    if handle == 0 {
        None
    } else {
        Some(&mut *(handle as *mut Engine))
    }
}

fn read_string(env: &mut JNIEnv, s: &JString) -> Option<String> {
    if s.is_null() {
        return None;
    }
    env.get_string(s).ok().map(|s| s.into())
}

fn new_jstring(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// Builds an engine from a set of filter list texts. Returns 0 on failure.
#[no_mangle]
pub extern "system" fn Java_app_strata_browser_adblock_AdblockNative_nativeCreate(
    mut env: JNIEnv,
    _class: JClass,
    lists: JObjectArray,
) -> jlong {
    guard(0, || {
        let len = env.get_array_length(&lists).unwrap_or(0);
        let mut texts = Vec::with_capacity(len as usize);
        for i in 0..len {
            let Ok(obj) = env.get_object_array_element(&lists, i) else {
                continue;
            };
            let js = JString::from(obj);
            if let Some(text) = read_string(&mut env, &js) {
                texts.push(text);
            }
            let _ = env.delete_local_ref(js);
        }
        let engine = core::build_engine(texts);
        Box::into_raw(Box::new(engine)) as jlong
    })
}

/// Restores an engine previously produced by `nativeSerialize`. Returns 0 if the data is
/// corrupt or from an incompatible crate version.
#[no_mangle]
pub extern "system" fn Java_app_strata_browser_adblock_AdblockNative_nativeDeserialize(
    env: JNIEnv,
    _class: JClass,
    data: JByteArray,
) -> jlong {
    guard(0, || {
        let Ok(bytes) = env.convert_byte_array(&data) else {
            return 0;
        };
        let mut engine = Engine::new_with_filter_set(FilterSet::new(false));
        match engine.deserialize(&bytes) {
            Ok(()) => Box::into_raw(Box::new(engine)) as jlong,
            Err(_) => 0,
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_app_strata_browser_adblock_AdblockNative_nativeSerialize(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jbyteArray {
    guard(std::ptr::null_mut(), || {
        let Some(engine) = (unsafe { engine_ref(handle) }) else {
            return std::ptr::null_mut();
        };
        let bytes = engine.serialize();
        env.byte_array_from_slice(&bytes)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut())
    })
}

/// Loads redirect and scriptlet resources (Brave/uBO `resources.json` format). Must be called
/// before the engine is shared with other threads.
#[no_mangle]
pub extern "system" fn Java_app_strata_browser_adblock_AdblockNative_nativeUseResources(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    json: JString,
) -> jboolean {
    guard(JNI_FALSE, || {
        let Some(engine) = (unsafe { engine_mut(handle) }) else {
            return JNI_FALSE;
        };
        let Some(text) = read_string(&mut env, &json) else {
            return JNI_FALSE;
        };
        match serde_json::from_str::<Vec<Resource>>(&text) {
            Ok(resources) => {
                engine.use_resources(resources);
                JNI_TRUE
            }
            Err(_) => JNI_FALSE,
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_app_strata_browser_adblock_AdblockNative_nativeDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    guard((), || {
        if handle != 0 {
            unsafe { drop(Box::from_raw(handle as *mut Engine)) };
        }
    })
}

/// Hot path. Returns null when the request may proceed, otherwise:
/// - `"B"` block
/// - `"R<data-url>"` serve the redirect resource instead
/// - `"W<url>"` the request should be rewritten (e.g. `removeparam`)
#[no_mangle]
pub extern "system" fn Java_app_strata_browser_adblock_AdblockNative_nativeMatch(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    url: JString,
    source_url: JString,
    request_type: jint,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let Some(engine) = (unsafe { engine_ref(handle) }) else {
            return std::ptr::null_mut();
        };
        let Some(url) = read_string(&mut env, &url) else {
            return std::ptr::null_mut();
        };
        let source = read_string(&mut env, &source_url).unwrap_or_default();
        let kind = REQUEST_TYPES
            .get(request_type as usize)
            .copied()
            .unwrap_or("other");
        match core::match_request(engine, &url, &source, kind) {
            core::Verdict::Allow => std::ptr::null_mut(),
            core::Verdict::Block => new_jstring(&mut env, "B"),
            core::Verdict::Redirect(data) => new_jstring(&mut env, &format!("R{data}")),
            core::Verdict::Rewrite(to) => new_jstring(&mut env, &format!("W{to}")),
        }
    })
}

#[derive(Serialize)]
struct CosmeticPayload<'a> {
    hide: Vec<&'a String>,
    procedural: Vec<&'a String>,
    exceptions: Vec<&'a String>,
    script: &'a str,
    generichide: bool,
}

/// Returns a JSON object with the cosmetic resources for a page URL.
#[no_mangle]
pub extern "system" fn Java_app_strata_browser_adblock_AdblockNative_nativeUrlCosmetic(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    url: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let Some(engine) = (unsafe { engine_ref(handle) }) else {
            return std::ptr::null_mut();
        };
        let Some(url) = read_string(&mut env, &url) else {
            return std::ptr::null_mut();
        };
        let res = core::url_cosmetic_resources(engine, &url);
        let payload = CosmeticPayload {
            hide: res.hide_selectors.iter().collect(),
            procedural: res.procedural_actions.iter().collect(),
            exceptions: res.exceptions.iter().collect(),
            script: &res.injected_script,
            generichide: res.generichide,
        };
        let json = serde_json::to_string(&payload).unwrap_or_else(|_| "{}".into());
        new_jstring(&mut env, &json)
    })
}

/// Generic class/id hiding. Inputs are newline separated; exceptions come back from the
/// `exceptions` array of `nativeUrlCosmetic`. Returns newline separated selectors.
#[no_mangle]
pub extern "system" fn Java_app_strata_browser_adblock_AdblockNative_nativeHiddenSelectors(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    classes: JString,
    ids: JString,
    exceptions: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let Some(engine) = (unsafe { engine_ref(handle) }) else {
            return std::ptr::null_mut();
        };
        let classes = read_string(&mut env, &classes).unwrap_or_default();
        let ids = read_string(&mut env, &ids).unwrap_or_default();
        let exceptions = read_string(&mut env, &exceptions).unwrap_or_default();
        let exceptions: HashSet<String> = exceptions
            .split('\n')
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .collect();
        let selectors = engine.hidden_class_id_selectors(
            classes.split('\n').filter(|s| !s.is_empty()),
            ids.split('\n').filter(|s| !s.is_empty()),
            &exceptions,
        );
        if selectors.is_empty() {
            return std::ptr::null_mut();
        }
        let selectors: Vec<String> = selectors.into_iter().map(|s| core::restore_procedural_args(s, false)).collect();
        new_jstring(&mut env, &selectors.join("\n"))
    })
}
