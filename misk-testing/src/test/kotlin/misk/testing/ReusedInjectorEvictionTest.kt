package misk.testing

import com.google.common.testing.GcFinalization
import com.google.common.util.concurrent.AbstractIdleService
import com.google.common.util.concurrent.Service
import com.google.inject.Injector
import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.lang.ref.WeakReference
import misk.MiskTestingServiceModule
import misk.ServiceManagerModule
import misk.ServiceModule
import misk.inject.KAbstractModule
import misk.inject.ReusableTestModule
import misk.logging.LogCollector
import misk.logging.LogCollectorModule
import misk.logging.QueuedLogCollector
import misk.logging.getLogger
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener

/** Runs from the `injectorReuseLruTest` task, which turns on injector reuse with an LRU size of 1. */
class ReusedInjectorEvictionTest {
  @Test
  fun `an evicted injector can be garbage collected`() {
    assumeReuseWithLruSizeOfOne()
    runFixtures(FirstFixture::class.java, SecondFixture::class.java)

    GcFinalization.awaitClear(firstInjector!!)
  }

  @Test
  fun `the exit hook stops the services of cached injectors`() {
    assumeReuseWithLruSizeOfOne()
    runFixtures(FirstFixture::class.java)
    val service = firstInjector!!.get()!!.getInstance(IdleService::class.java)
    assertThat(service.isRunning).isTrue()

    MiskTestExtension.stopRunningReusedInjectors()

    assertThat(service.state()).isEqualTo(Service.State.TERMINATED)
  }

  @Test
  fun `the exit hook stops a cached injector whose module changed`() {
    assumeReuseWithLruSizeOfOne()
    runFixtures(MutableModuleFixture::class.java)
    val service = mutatedInjector!!.get()!!.getInstance(IdleService::class.java)
    assertThat(service.isRunning).isTrue()

    MiskTestExtension.stopRunningReusedInjectors()

    assertThat(service.state()).isEqualTo(Service.State.TERMINATED)
  }

  @Test
  fun `a non-reused injector can be garbage collected after its services ran`() {
    assumeReuseWithLruSizeOfOne()
    runFixtures(NonReusedFixture::class.java)

    GcFinalization.awaitClear(nonReusedInjector!!)
  }

  @Test
  fun `an idle reused log collector does not retain other tests' log arguments`() {
    assumeReuseWithLruSizeOfOne()
    runFixtures(ReusedLogCollectorFixture::class.java, LoggingFixture::class.java)

    GcFinalization.awaitClear(loggedSentinel!!)
    assertThat(reusedLogCollectorInjector!!.get()).isNotNull()
  }

  @Test
  fun `a reused log collector sees only its own test's logs`() {
    assumeReuseWithLruSizeOfOne()
    reusedLogCollectorRuns = 0
    runFixtures(
      ReusedLogCollectorFixture::class.java,
      LoggingFixture::class.java,
      ReusedLogCollectorFixture::class.java,
    )

    assertThat(reusedLogCollectorRuns).isEqualTo(2)
  }

  @Test
  fun `a reused log collector is paused even when an after-each callback throws`() {
    assumeReuseWithLruSizeOfOne()
    System.setProperty(FIXTURE_PROPERTY, "true")
    try {
      val listener = SummaryGeneratingListener()
      LauncherFactory.create()
        .execute(
          LauncherDiscoveryRequestBuilder.request()
            .selectors(selectClass(ThrowingAfterEachFixture::class.java))
            .build(),
          listener,
        )
      assertThat(listener.summary.testsFailedCount).isEqualTo(1)
    } finally {
      System.clearProperty(FIXTURE_PROPERTY)
    }

    getLogger<ReusedInjectorEvictionTest>().info("logged after the fixture")
    assertThat(throwingFixtureLogCollector!!.get()!!.takeMessages()).isEmpty()
  }

  private fun assumeReuseWithLruSizeOfOne() {
    assumeTrue(System.getenv("MISK_TEST_REUSE_INJECTOR") == "true")
    assumeTrue(System.getenv("MISK_TEST_REUSE_LRU_SIZE") == "1")
  }

  private fun runFixtures(vararg fixtures: Class<*>) {
    System.setProperty(FIXTURE_PROPERTY, "true")
    try {
      fixtures.forEach { runFixture(it) }
    } finally {
      System.clearProperty(FIXTURE_PROPERTY)
    }
  }

  private fun runFixture(fixture: Class<*>) {
    val listener = SummaryGeneratingListener()
    LauncherFactory.create()
      .execute(LauncherDiscoveryRequestBuilder.request().selectors(selectClass(fixture)).build(), listener)
    assertThat(listener.summary.testsSucceededCount).isEqualTo(1)
  }

  @MiskTest(startService = true)
  @EnabledIfSystemProperty(named = FIXTURE_PROPERTY, matches = "true")
  class FirstFixture {
    @MiskTestModule val module = FirstModule()

    @Inject lateinit var injector: Injector

    @Test
    fun `records the injector`() {
      firstInjector = WeakReference(injector)
    }
  }

  @MiskTest(startService = true)
  @EnabledIfSystemProperty(named = FIXTURE_PROPERTY, matches = "true")
  class SecondFixture {
    @MiskTestModule val module = SecondModule()

    @Test fun `evicts the first injector`() {}
  }

  @MiskTest(startService = true)
  @EnabledIfSystemProperty(named = FIXTURE_PROPERTY, matches = "true")
  class MutableModuleFixture {
    @MiskTestModule val module = MutableModule()

    @Inject lateinit var injector: Injector

    @Test
    fun `changes the module after its injector is cached`() {
      mutatedInjector = WeakReference(injector)
      module.label = "changed"
    }
  }

  @MiskTest(startService = true)
  @EnabledIfSystemProperty(named = FIXTURE_PROPERTY, matches = "true")
  class NonReusedFixture {
    // Anonymous, so not a ReusableTestModule, and it captures this test instance.
    @MiskTestModule
    val module =
      object : KAbstractModule() {
        override fun configure() {
          install(ServiceManagerModule())
          install(ServiceModule<IdleService>())
          bind<NonReusedFixture>().toInstance(this@NonReusedFixture)
        }
      }

    @Inject lateinit var injector: Injector

    // Not an @Inject field, so it survives uninjection and keeps the injector reachable from the test instance.
    private var retainedInjector: Injector? = null

    @Test
    fun `records the injector`() {
      retainedInjector = injector
      nonReusedInjector = WeakReference(injector)
    }
  }

  @MiskTest(startService = true)
  @EnabledIfSystemProperty(named = FIXTURE_PROPERTY, matches = "true")
  class ReusedLogCollectorFixture {
    @MiskTestModule val module = LogCollectorTestModule()

    @Inject lateinit var injector: Injector
    @Inject lateinit var logCollector: LogCollector

    @Test
    fun `collects its own logs`() {
      reusedLogCollectorInjector = WeakReference(injector)
      getLogger<ReusedLogCollectorFixture>().info("logged by the reused fixture")
      assertThat(logCollector.takeMessages()).containsExactly("logged by the reused fixture")
      reusedLogCollectorRuns++
    }
  }

  @MiskTest(startService = false)
  @EnabledIfSystemProperty(named = FIXTURE_PROPERTY, matches = "true")
  class LoggingFixture {
    // Not a ReusableTestModule, so this test doesn't evict the cached reused injector.
    @MiskTestModule val module = object : KAbstractModule() {}

    @Test
    fun `logs a sentinel argument`() {
      val sentinel = Any()
      loggedSentinel = WeakReference(sentinel)
      getLogger<LoggingFixture>().info("logged by another test: {}", sentinel)
    }
  }

  @MiskTest(startService = true)
  @EnabledIfSystemProperty(named = FIXTURE_PROPERTY, matches = "true")
  class ThrowingAfterEachFixture {
    @MiskTestModule val module = ThrowingAfterEachModule()

    @Inject lateinit var logCollector: QueuedLogCollector

    @Test
    fun `logs before a failing after-each callback`() {
      throwingFixtureLogCollector = WeakReference(logCollector)
      getLogger<ThrowingAfterEachFixture>().info("logged by the failing fixture")
    }
  }

  class LogCollectorTestModule : ReusableTestModule() {
    override fun configure() {
      install(MiskTestingServiceModule())
      install(LogCollectorModule())
    }
  }

  class ThrowingAfterEachModule : ReusableTestModule() {
    override fun configure() {
      install(MiskTestingServiceModule())
      install(LogCollectorModule())
      multibind<AfterEachCallback>().to<ThrowingAfterEach>()
    }
  }

  class ThrowingAfterEach @Inject constructor() : AfterEachCallback {
    override fun afterEach(context: ExtensionContext) {
      throw IllegalStateException("after-each failed")
    }
  }

  class MutableModule(var label: String = "initial") : ReusableTestModule() {
    override fun configure() {
      install(ServiceManagerModule())
      install(ServiceModule<IdleService>())
    }
  }

  class FirstModule : ReusableTestModule() {
    override fun configure() {
      install(ServiceManagerModule())
      install(ServiceModule<IdleService>())
    }
  }

  class SecondModule : ReusableTestModule() {
    override fun configure() {
      install(ServiceManagerModule())
      install(ServiceModule<IdleService>())
    }
  }

  @Singleton
  class IdleService @Inject constructor() : AbstractIdleService() {
    override fun startUp() {}

    override fun shutDown() {}
  }

  companion object {
    private const val FIXTURE_PROPERTY = "misk.testing.reusedInjectorEvictionFixture"
    private var firstInjector: WeakReference<Injector>? = null
    private var mutatedInjector: WeakReference<Injector>? = null
    private var nonReusedInjector: WeakReference<Injector>? = null
    private var reusedLogCollectorInjector: WeakReference<Injector>? = null
    private var reusedLogCollectorRuns = 0
    private var loggedSentinel: WeakReference<Any>? = null
    private var throwingFixtureLogCollector: WeakReference<QueuedLogCollector>? = null
  }
}
