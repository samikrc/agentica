package agentica.observability

import io.opentelemetry.api.common.{AttributeKey, Attributes}
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.`export`.BatchSpanProcessor
import java.time.Duration

/**
 *  Manages OpenTelemetry tracer lifecycle and initialization.
 *  Gated behind the `AGENTICA_OTLP` environment variable.
 *  When unset, returns [[NoOpOTelTracer]] with zero overhead.
 */
object OTelService
{
    private lazy val defaultTracer: OTelTracer = initFromEnv()

    /**
     *  Returns the active [[OTelTracer]] instance.
     *  @return Live tracer if `AGENTICA_OTLP` is configured, otherwise [[NoOpOTelTracer]].
     */
    def tracer: OTelTracer = defaultTracer

    /**
     *  Initialises an [[OTelTracer]] targeting the given endpoint.
     *  @param rawEndpoint  OTLP collector endpoint (e.g. `"http://localhost:4318"` or `"http://localhost:4317"`).
     *  @return An active [[OTelTracer]].
     */
    def createTracer(rawEndpoint: String): OTelTracer =
    {
        val endpoint = if (rawEndpoint == "1" || rawEndpoint.equalsIgnoreCase("true"))
            // Bare opt-in flag (no endpoint given): default to the standard OTLP/gRPC
            // port, which both the documented Phoenix compose file and generic
            // OTLP collectors listen on.
            "http://localhost:4317"
        else rawEndpoint

        val resource = Resource.getDefault.merge(
            Resource.create(
                Attributes.of(
                    AttributeKey.stringKey("service.name"), "agentica"
                )
            )
        )

        val spanExporter = if (endpoint.contains(":4317"))
        {
            OtlpGrpcSpanExporter.builder()
                .setEndpoint(endpoint)
                .build()
        }
        else
        {
            val httpUrl = if (endpoint.endsWith("/v1/traces")) endpoint
                          else endpoint.stripSuffix("/") + "/v1/traces"
            OtlpHttpSpanExporter.builder()
                .setEndpoint(httpUrl)
                .build()
        }

        val spanProcessor = BatchSpanProcessor.builder(spanExporter)
            .setScheduleDelay(Duration.ofMillis(250))
            .build()

        val tracerProvider = SdkTracerProvider.builder()
            .setResource(resource)
            .addSpanProcessor(spanProcessor)
            .build()

        val openTelemetry = OpenTelemetrySdk.builder()
            .setTracerProvider(tracerProvider)
            .build()

        sys.addShutdownHook {
            try tracerProvider.close()
            catch { case _: Throwable => () }
        }

        TraceLogger.info("-", "otlp_tracer_initialized", Map("endpoint" -> endpoint))
        new LiveOTelTracer(openTelemetry.getTracer("agentica"), tracerProvider)
    }

    /**
     *  Initialises the default [[OTelTracer]] from the `AGENTICA_OTLP` environment variable.
     *  @return Configured [[LiveOTelTracer]] or [[NoOpOTelTracer]] if unset or failed.
     */
    private def initFromEnv(): OTelTracer =
    {
        sys.env.get("AGENTICA_OTLP").map(_.trim).filter(_.nonEmpty) match
        {
            case None =>
                NoOpOTelTracer
            case Some(endpoint) =>
                try createTracer(endpoint)
                catch
                {
                    case ex: Throwable =>
                        TraceLogger.warn("-", "otlp_tracer_init_failed", Map("error" -> ex.getMessage))
                        NoOpOTelTracer
                }
        }
    }
}
