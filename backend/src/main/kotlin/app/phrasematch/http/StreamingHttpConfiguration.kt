package app.phrasematch.http

import java.time.Duration
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/**
 * The HTTP-side bounds poc-plan §6 puts on serving: MVC's async support runs on
 * a fixed pool of [STREAM_WORKERS] streaming workers with a queue of
 * [STREAM_QUEUE_CAPACITY] waiting submissions, and an open stream lives at most
 * [STREAM_TIMEOUT] — the §6 ceiling "the stream to ten seconds on the server".
 *
 * Both bounds are one owner on purpose:
 *
 * - The pool is a bean, handed to MVC's async support *and* injected into
 *   [LookupController], which submits each lookup run to it. MVC's own async
 *   dispatching and the streams it serves therefore share one bounded set of
 *   threads rather than each keeping a private pool that could double the
 *   process's concurrent work; and because the controller submits before the
 *   stream opens, a submission this pool refuses is a before-the-stream
 *   refusal [LookupController] can answer with the §4 envelope.
 *   `ThreadPoolTaskExecutor`'s default rejection policy is abort — it throws
 *   [org.springframework.core.task.TaskRejectedException] instead of blocking
 *   the submitter, which is exactly §6's "refuse overload rather than
 *   accumulate unbounded work". A pool that queued without bound, or whose
 *   submission blocked the request thread waiting for a worker, would turn
 *   overload into latency the client cannot see.
 *
 *   Declaring this bean is also what replaces Spring MVC's default
 *   per-request-thread executor for async handling, and it makes Spring Boot's
 *   own `applicationTaskExecutor` back off: the process has exactly one task
 *   executor of this kind, the bounded one §6 asks for.
 *
 * - The timeout is set twice for the two ways a stream is bounded: on MVC's
 *   async support as the default async-request timeout, and on each
 *   `ResponseBodyEmitter` the controller creates (§4's stream events ride on MVC's
 *   async request processing, whose timeout is what ends a stream a stalled
 *   client or a stuck provider cannot otherwise close).
 *
 * The second bean registers T-008's [ApiRequestGuard] for the API route tree
 * only: §2 gives the loopback Host and Origin checks and §4's pre-decode body
 * cap to every route under `/api/v1`, and `/health` stays the unguarded local
 * liveness probe it is defined as. Registering the guard here rather than
 * component-scanning it in is what scopes it to those paths.
 */
@Configuration
class StreamingHttpConfiguration : WebMvcConfigurer {

    override fun configureAsyncSupport(configurer: AsyncSupportConfigurer) {
        configurer.setTaskExecutor(streamWorkers())
        configurer.setDefaultTimeout(STREAM_TIMEOUT.toMillis())
    }

    /**
     * The bounded streaming pool §6 asks for: four workers, a queue of eight,
     * and refusal beyond that. The queue is deliberately short — a submission
     * that has to wait eight deep is already waiting longer than the contract's
     * client is given for the whole lookup (§6 gives the client twelve seconds),
     * so the honest answer to a twelfth concurrent submission is the `busy`
     * envelope, not a place in line.
     */
    @Bean
    fun streamWorkers(): ThreadPoolTaskExecutor = ThreadPoolTaskExecutor().apply {
        setThreadNamePrefix("sse-stream-")
        corePoolSize = STREAM_WORKERS
        maxPoolSize = STREAM_WORKERS
        queueCapacity = STREAM_QUEUE_CAPACITY
    }

    /**
     * The §2/§4 request guard, mapped to the API tree.
     *
     * `asyncSupported` is set because the lookup route starts MVC async
     * request processing: a filter registered without it would make the
     * container refuse that start. The guard itself runs on the initial
     * request only ([org.springframework.web.filter.OncePerRequestFilter]
     * skips the async dispatch that later closes the stream), so it inspects
     * every API request exactly once.
     */
    @Bean
    fun apiRequestGuard(): FilterRegistrationBean<ApiRequestGuard> =
        FilterRegistrationBean(ApiRequestGuard()).apply {
            addUrlPatterns(API_URL_PATTERN)
            setAsyncSupported(true)
            // Ahead of every application filter, so no other filter can read
            // or buffer an API request body before the cap is applied.
            setOrder(API_GUARD_ORDER)
        }

    companion object {
        /** §6: four bounded MVC streaming workers. */
        const val STREAM_WORKERS: Int = 4

        /** §6: a short queue of eight behind them. */
        const val STREAM_QUEUE_CAPACITY: Int = 8

        /**
         * The capacity a submission is measured against: everything this pool
         * can hold running and waiting at once. Beyond it the pool refuses.
         */
        const val STREAM_CAPACITY: Int = STREAM_WORKERS + STREAM_QUEUE_CAPACITY

        /** §6: the server keeps an open stream for at most ten seconds. */
        val STREAM_TIMEOUT: Duration = Duration.ofSeconds(10)

        /** The route tree [ApiRequestGuard] is registered for: all of `/api/v1`. */
        const val API_URL_PATTERN: String = "/api/v1/*"

        /** Early, but after the container-level ordered filters Boot registers. */
        const val API_GUARD_ORDER: Int = -100
    }
}
