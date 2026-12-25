package agentica.platform

import java.util.Locale

/** Normalized operating-system kind for platform detection. */
enum PlatformOS
{
    case Windows, MacOS, Linux, Other
}

/**
 *  Host operating-system and CPU architecture details.
 *  @param osName  Operating-system name (`os.name`).
 *  @param osArch  CPU architecture (`os.arch`).
 */
case class Platform(osName: String, osArch: String)
{
    private val osLower = osName.toLowerCase(Locale.ROOT)
    private val archLower = osArch.toLowerCase(Locale.ROOT)

    /** Normalized operating-system kind. */
    val os: PlatformOS =
        if (osLower.contains("win")) PlatformOS.Windows
        else if (osLower.contains("mac") || osLower.contains("darwin")) PlatformOS.MacOS
        else if (osLower.contains("linux")) PlatformOS.Linux
        else PlatformOS.Other

    /**
     *  Returns the normalized host architecture.
     *  @return `x64`, `arm64`, or the lower-cased architecture value.
     */
    def architecture: String =
        if (archLower == "amd64" || archLower == "x86_64" || archLower == "x64") "x64"
        else if (archLower == "aarch64" || archLower == "arm64") "arm64"
        else archLower
}

object Platform
{
    /** Current host platform derived from JVM system properties. */
    val current: Platform = Platform(sys.props("os.name"), sys.props("os.arch"))

    /** Normalized current host operating-system kind. */
    val os: PlatformOS = current.os

    /** Normalized current host architecture. */
    val architecture: String = current.architecture
}
