package dev.phrasematch.android.fixture

import android.app.Application
import androidx.test.runner.AndroidJUnitRunner
import dev.phrasematch.android.PhraseMatchApplication
import dev.phrasematch.android.app.AppContainer
import java.lang.reflect.Field

// The instrumentation runner and the seam it installs (GH-58 split, issue #130).
//
// Every test in this ticket drives the app through a session a test chose, and
// the app reads that session from exactly one place: the Application it runs
// inside. `MainActivity` takes `(application as PhraseMatchApplication)
// .container`, so the seam cannot be a rule each test remembers — an activity
// launched before the container existed would build its ViewModel from the
// production container and the test would drive a backend it never picked.
// Something has to be true of the process before the first test method runs,
// and that something is this runner.
//
// The Application is created by the platform as the process starts, and
// `callApplicationOnCreate` is the instrumentation hook that surrounds it:
// the app's own `onCreate` builds its container (its DataStore, its database
// file, its connectivity callbacks) and publishes it in the property every
// activity reads, and the hook is called again around that same moment for the
// instrumentation's use. So the runner does not replace the Application —
// `PhraseMatchApplication` is final, and its startup is worth keeping, since
// what a test does not want is for a launched activity to hold a *different*
// container from the one its own test installed. The runner records the running
// application and its production container, and from then on the seam owns that
// property: while a test's [TestAppContainer] is open it is the application's
// container, and closing the container gives the app back the one it built.
//
// A test that installs nothing is unaffected: it launches the app exactly as it
// was launched before this seam existed. That is deliberate — the harness is
// what a test asks for, not something imposed on tests that never ask.

/** The instrumentation runner of this project: it publishes the fixture seam
 *  around the application's own startup, so a test's [TestAppContainer] is the
 *  container a launched activity really uses. */
class PhraseMatchTestRunner : AndroidJUnitRunner() {

    /** Let the app start as it always does, then hand its `container` property
     *  to the seam.
     *
     *  [super.callApplicationOnCreate] is what runs `Application.onCreate`, so
     *  the production container exists by the time the seam is attached and
     *  becomes the fallback the app is returned to when a test closes its own. */
    override fun callApplicationOnCreate(app: Application) {
        super.callApplicationOnCreate(app)
        val application = app as? PhraseMatchApplication ?: error(
            "the instrumentation process runs ${app.javaClass.name}, not PhraseMatchApplication — " +
                "the test seam has no container property to take over",
        )
        TestApplicationSeam.attach(application)
    }
}

/** The seam between the running instrumentation process and the container a
 *  test installed.
 *
 *  `PhraseMatchApplication.container` is the app's dependency graph, and it is
 *  write-once on purpose: `lateinit` with a private setter, because production
 *  has exactly one container per process and must not be able to lose it. A
 *  test needs a different one there, and this is the one write the class does
 *  not allow any other way — so the seam makes it reflectively, once at attach
 *  and again on every install and uninstall. It is a test-only write into an
 *  instance the test runner is running inside; if the property is ever renamed,
 *  attaching fails loudly rather than leaving a launched activity with a
 *  container no test chose.
 *
 *  The seam is attached from [PhraseMatchTestRunner] after the app's own
 *  `onCreate`, and [install] and [uninstall] belong to [TestAppContainer]:
 *  opening a container makes its session the application's, and closing the
 *  container that owns the seam restores the container the app built — a
 *  closing container that no longer owns it publishes nothing, so it cannot
 *  evict a newer test's session. A leaked container can therefore never hand a
 *  later test a closed database. */
object TestApplicationSeam {

    private val lock = Any()

    private var application: PhraseMatchApplication? = null
    private var productionContainer: AppContainer? = null
    private var installed: TestAppContainer? = null

    private val containerField: Field by lazy {
        val field = try {
            PhraseMatchApplication::class.java.getDeclaredField(CONTAINER_PROPERTY)
        } catch (renamed: NoSuchFieldException) {
            throw IllegalStateException(
                "PhraseMatchApplication no longer has a \"$CONTAINER_PROPERTY\" property " +
                    "for the instrumentation test seam to set",
                renamed,
            )
        }
        field.also { it.isAccessible = true }
    }

    /** Take over [owner]'s container property, keeping what the app built as the
     *  state a closed container returns to.
     *
     *  Called after the application's `onCreate`, so [AppContainer] is already
     *  populated, and before any test method runs, so every activity any test
     *  launches finds a container — this one, or the one a test installed. */
    internal fun attach(owner: PhraseMatchApplication) {
        val builtByApplication = owner.container
        synchronized(lock) {
            application = owner
            productionContainer = builtByApplication
            installed = null
        }
    }

    /** Make [container]'s session the application's container. */
    internal fun install(container: TestAppContainer) {
        val owner: PhraseMatchApplication
        synchronized(lock) {
            installed = container
            owner = application ?: return
        }
        publish(owner, container.appContainer)
    }

    /** Return the application to its own container, but only if [container] is
     *  what is installed: a closing older container must not evict a newer one.
     *
     *  Anything else — a newer container took the seam, or this one already
     *  uninstalled and is being closed again, which [TestAppContainer.close]
     *  allows — publishes nothing. The container that owns the seam is still
     *  open, and the app must keep the session that test chose rather than be
     *  handed the production one behind its back. */
    internal fun uninstall(container: TestAppContainer) {
        val owner: PhraseMatchApplication
        val fallback: AppContainer
        synchronized(lock) {
            if (installed !== container) return
            installed = null
            owner = application ?: return
            fallback = productionContainer ?: return
        }
        publish(owner, fallback)
    }

    private fun publish(owner: PhraseMatchApplication, container: AppContainer) {
        try {
            containerField.set(owner, container)
        } catch (refused: ReflectiveOperationException) {
            throw IllegalStateException(
                "the instrumentation test seam could not set PhraseMatchApplication.$CONTAINER_PROPERTY",
                refused,
            )
        }
    }

    private const val CONTAINER_PROPERTY = "container"
}
