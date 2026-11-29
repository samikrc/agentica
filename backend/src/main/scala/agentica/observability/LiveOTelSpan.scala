package agentica.observability

import io.opentelemetry.api.trace.{Span, StatusCode}

/**
 *  Live implementation of [[OTelSpan]] wrapping an active OpenTelemetry [[Span]].
 *  @param span Underlying OpenTelemetry span.
 */
class LiveOTelSpan(val span: Span) extends OTelSpan
{
    override def end(): Unit = span.end()

    override def setAttribute(key: String, value: String): OTelSpan =
    {
        span.setAttribute(key, value)
        this
    }

    override def setAttribute(key: String, value: Long): OTelSpan =
    {
        span.setAttribute(key, value)
        this
    }

    override def setAttribute(key: String, value: Boolean): OTelSpan =
    {
        span.setAttribute(key, value)
        this
    }

    override def recordError(message: String): OTelSpan =
    {
        span.setStatus(StatusCode.ERROR, message)
        span.recordException(new RuntimeException(message))
        this
    }
}
