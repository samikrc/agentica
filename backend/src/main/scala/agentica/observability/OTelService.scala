package agentica.observability

import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.{AttributeKey, Attributes}
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.`export`.BatchSpanProcessor
import java.time.Duration
import scala.util.control.NonFatal

/**
 *  Env-gated access to an OpenTelemetry [[Tracer]] for dev-time span export.
 *
 *  Instrumentation uses the OpenTelemetry API directly: when `AGENTICA_OTLP` is
 *  unset (or SDK initialisation fails), [[tracer]] is the API's built-in no-op
 *  implementation, so span calls cost nothing and nothing leaves the machine.
 */
object OTelService
{
    private lazy val defaultTracer: Tracer = initFromEnv()

    /**
     *  Returns the process-wide [[Tracer]].
     *  @return SDK-backed tracer if `AGENTICA_OTLP` is configured, otherwise the no-op tracer.
     */
    def tracer: Tracer = defaultTracer

    /**
     *  Builds an SDK tracer provider exporting to the given OTLP endpoint.
     *  endpoints containing `:4317` use OTLP/gRPC; anything else uses OTLP/HTTP
     *  protobuf with `/v1/traces` appended when missing. Registers a JVM shutdown
     *  hook that closes the provider (flushing the batch processor).
     *  @param rawEndpoint  OTLP collector endpoint, or `"1"`/`"true"` for the default
     *                      localhost gRPC port.
     *  @return Configured [[SdkTracerProvider]]; callers obtain tracers via `.get(name)`.
     */
    def createProvider(rawEndpoint: String): SdkTracerProvider =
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

        sys.addShutdownHook {
            try tracerProvider.close()
            catch { case NonFatal(_) => () }
        }

        TraceLogger.info("-", "otlp_tracer_initialized", Map("endpoint" -> endpoint))
        tracerProvider
    }

    /**
     *  Initialises the default [[Tracer]] from the `AGENTICA_OTLP` environment variable.
     *  @return SDK-backed tracer, or the no-op tracer if unset or initialisation failed.
     */
    private def initFromEnv(): Tracer =
    {
        sys.env.get("AGENTICA_OTLP").map(_.trim).filter(_.nonEmpty) match
        {
            case None =>
                OpenTelemetry.noop().getTracer("agentica")
            case Some(endpoint) =>
                try createProvider(endpoint).get("agentica")
                catch
                {
                    case NonFatal(ex) =>
                        TraceLogger.warn("-", "otlp_tracer_init_failed", Map("error" -> ex.getMessage))
                        OpenTelemetry.noop().getTracer("agentica")
                }
        }
    }

    /**
     *  Computes a privacy-preserving 16-character hex SHA-256 hash of tool argument JSON.
     *  Ensures arguments are correlated in traces without exposing sensitive document content.
     *  @param argsJson Tool arguments JSON string.
     *  @return Hex hash string or `"empty"` if arguments are blank.
     */
    def hashArgs(argsJson: String): String =
    {
        if (argsJson == null || argsJson.trim.isEmpty || argsJson == "{}") "empty"
        else
        {
            val md    = java.security.MessageDigest.getInstance("SHA-256")
            val bytes = md.digest(argsJson.getBytes(java.nio.charset.StandardCharsets.UTF_8))
            bytes.take(8).map("%02x".format(_)).mkString
        }
    }
}
