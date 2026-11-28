package app.strata.browser.adblock

/** JNI surface of `rust/adblock-jni` (Brave's adblock-rust). Handles are opaque pointers. */
object AdblockNative {
    val loaded: Boolean = runCatching { System.loadLibrary("strata_adblock") }.isSuccess

    @JvmStatic external fun nativeCreate(lists: Array<String>): Long
    @JvmStatic external fun nativeDeserialize(data: ByteArray): Long
    @JvmStatic external fun nativeSerialize(handle: Long): ByteArray?
    @JvmStatic external fun nativeUseResources(handle: Long, json: String): Boolean
    @JvmStatic external fun nativeDestroy(handle: Long)

    /** null = allow, "B" = block, "R<data-url>" = redirect resource, "W<url>" = rewritten URL. */
    @JvmStatic external fun nativeMatch(handle: Long, url: String, sourceUrl: String, requestType: Int): String?
    @JvmStatic external fun nativeUrlCosmetic(handle: Long, url: String): String?
    @JvmStatic external fun nativeHiddenSelectors(handle: Long, classes: String, ids: String, exceptions: String): String?

    // Request types, index-aligned with REQUEST_TYPES in lib.rs.
    const val TYPE_OTHER = 0
    const val TYPE_DOCUMENT = 1
    const val TYPE_SUBDOCUMENT = 2
    const val TYPE_STYLESHEET = 3
    const val TYPE_SCRIPT = 4
    const val TYPE_IMAGE = 5
    const val TYPE_FONT = 6
    const val TYPE_MEDIA = 7
    const val TYPE_XHR = 8
    const val TYPE_WEBSOCKET = 9
    const val TYPE_PING = 10
    const val TYPE_OBJECT = 11
}
