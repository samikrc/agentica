package agentica.observability

/**
 *  Zero-cost no-op implementation of [[OTelSpan]] used when OTLP export is disabled.
 */
object NoOpOTelSpan extends OTelSpan
{
    override def end(): Unit = ()

    override def setAttribute(key: String, value: String): OTelSpan = this

    override def setAttribute(key: String, value: Long): OTelSpan = this

    override def setAttribute(key: String, value: Boolean): OTelSpan = this

    override def recordError(message: String): OTelSpan = this
}
