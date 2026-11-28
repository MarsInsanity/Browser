package app.strata.browser

import androidx.lifecycle.ProcessLifecycleOwner
import org.robolectric.TestLifecycleApplication
import java.lang.reflect.Method

/**
 * What Robolectric runs in place of [StrataApp] (it looks for "Test" + the manifest's application
 * class), a new one for every test. The process lifecycle outlives the tests: without this, each
 * test's app (store, engine and its WebViews, database) stays reachable from its process observer
 * for the whole run, and every earlier app would answer a test that moves the process lifecycle.
 */
class TestStrataApp : StrataApp(), TestLifecycleApplication {
    override fun beforeTest(method: Method) {}

    override fun prepareTest(test: Any) {}

    override fun afterTest(method: Method) {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(processObserver)
    }
}
