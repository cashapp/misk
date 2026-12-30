package misk.web.concurrencylimits

import com.google.inject.Provider
import com.netflix.concurrency.limits.limit.Gradient2Limit
import java.time.Duration
import java.util.concurrent.TimeUnit
import misk.asAction
import misk.web.ConcurrencyLimiterConfig
import misk.web.DispatchMechanism
import misk.web.Get
import misk.web.actions.WebAction
import misk.web.interceptors.FakeNanoClock
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class ConcurrencyLimitsModuleTest {
  private val clock = FakeNanoClock()
  private val action = FastAction::call.asAction(DispatchMechanism.GET)

  @Test
  fun `limiter measures round trips in nanoseconds`() {
    val limit = Gradient2Limit.newDefault()
    val limiter = limiterFactory(limit).create(action)!!

    for (callDuration in listOf(Duration.ofNanos(300_000), Duration.ofMillis(5))) {
      val listener = limiter.acquire(action.name).get()
      clock.add(callDuration)
      listener.onSuccess()
      assertThat(limit.getLastRtt(TimeUnit.NANOSECONDS)).isEqualTo(callDuration.toNanos())
    }
  }

  @Test
  fun `sub-millisecond calls under load keep the limit`() {
    val limit = Gradient2Limit.newDefault()
    val limiter = limiterFactory(limit).create(action)!!

    // Hold enough calls in flight that the limit is not app limited and updates on every sample.
    repeat(10) { limiter.acquire(action.name).get() }
    repeat(100) {
      val listener = limiter.acquire(action.name)
      assertThat(listener).isPresent
      clock.add(Duration.ofNanos(300_000))
      listener.get().onSuccess()
    }
    assertThat(limit.limit).isGreaterThanOrEqualTo(20)
  }

  private fun limiterFactory(limit: Gradient2Limit) =
    ConcurrencyLimitsModule(ConcurrencyLimiterConfig()).concurrencyLimiterFactory(Provider { limit }, clock)

  private class FastAction : WebAction {
    @Get("/fast") fun call(): String = "fast"
  }
}
