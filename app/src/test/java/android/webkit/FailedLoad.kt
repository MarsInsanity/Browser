package android.webkit

/** Why a page didn't load, for tests: the SDK keeps [WebResourceError]'s constructor to its own package. */
class FailedLoad(private val code: Int, private val description: String) : WebResourceError() {
    override fun getErrorCode() = code
    override fun getDescription(): CharSequence = description
}
