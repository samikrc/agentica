package agentica.shell

/**
 *  Single parsed command in the Agentica tool-call protocol.
 *
 *  Native function calls (`family_verb` name plus JSON arguments) are converted
 *  into this structure by [[CommandRegistry.commandFromNative]]; its canonical
 *  display form is `family_verb key=value key2="quoted value"`.
 *
 *  @param family  Tool family name, e.g. `"files"`, `"memory"`, `"llm"`.
 *  @param verb    Action within the family, e.g. `"read"`, `"set"`, `"summarize"`.
 *  @param args    Key-value argument map; values are already unquoted and unescaped.
 */
case class Command(
    family: String,
    verb:   String,
    args:   Map[String, String]
)
{
    /**
     *  Canonical `family_verb` identifier, e.g. `"files_read"`.
     *  @return  Tool identifier used in schemas, dispatch, and events.
     */
    def fullName: String = s"${family}_$verb"
}
