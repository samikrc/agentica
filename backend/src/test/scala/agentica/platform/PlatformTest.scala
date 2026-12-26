package agentica.platform

import org.scalatest.funsuite.AnyFunSuite

/** Unit tests for platform detection and architecture normalization. */
class PlatformTest extends AnyFunSuite
{
    test("Darwin is classified as macOS rather than Windows") {
        assert(Platform("Darwin", "arm64").os == PlatformOS.MacOS)
        assert(Platform("Mac OS X", "x86_64").os == PlatformOS.MacOS)
    }

    test("Windows and Linux names are classified correctly") {
        assert(Platform("Windows 11", "amd64").os == PlatformOS.Windows)
        assert(Platform("Linux", "aarch64").os == PlatformOS.Linux)
    }

    test("architecture aliases normalize to x64 and arm64") {
        assert(Platform("Linux", "amd64").architecture == "x64")
        assert(Platform("Linux", "x86_64").architecture == "x64")
        assert(Platform("Linux", "aarch64").architecture == "arm64")
    }
}
