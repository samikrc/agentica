package agentica.observability

/**
 *  Lifecycle handle for an OpenTelemetry span emitted during an agent run.
 */
trait OTelSpan
{
    /**
     *  Completes the span and records its end timestamp.
     */
    def end(): Unit

    /**
     *  Sets a string attribute on this span.
     *  @param key   Attribute key.
     *  @param value Attribute string value.
     *  @return This span handle for chaining.
     */
    def setAttribute(key: String, value: String): OTelSpan

    /**
     *  Sets a numeric attribute on this span.
     *  @param key   Attribute key.
     *  @param value Attribute numeric value.
     *  @return This span handle for chaining.
     */
    def setAttribute(key: String, value: Long): OTelSpan

    /**
     *  Sets a boolean attribute on this span.
     *  @param key   Attribute key.
     *  @param value Attribute boolean value.
     *  @return This span handle for chaining.
     */
    def setAttribute(key: String, value: Boolean): OTelSpan

    /**
     *  Records an error message and marks the span status as ERROR.
     *  @param message Error description.
     *  @return This span handle for chaining.
     */
    def recordError(message: String): OTelSpan
}
