package agentica.doc

import org.scalatest.funsuite.AnyFunSuite
import java.awt.image.BufferedImage
import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.Base64
import javax.imageio.ImageIO

/** Unit tests for shared source-image normalization and safety limits. */
class ImageNormalizerTest extends AnyFunSuite
{
    test("EXIF orientation 6 rotates the decoded image before scaling") {
        val jpeg = jpegWithExifOrientation(jpegBytes(sourceImage(4, 2)), orientation = 6)
        val normalized = ImageNormalizer.normalizeToPNG(jpeg, maxDimension = 100)

        assert(normalized.isRight, s"normalization failed: ${normalized.left.toOption.getOrElse("")}")
        val image = ImageIO.read(new ByteArrayInputStream(normalized.toOption.get.pngBytes))
        assert((image.getWidth, image.getHeight) == ((2, 4)))
    }

    test("EXIF orientation 6 affine transform preserves rotated visual positions") {
        val source = new BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB)
        val graphics = source.createGraphics()
        graphics.setColor(java.awt.Color.WHITE)
        graphics.fillRect(0, 0, 40, 20)
        graphics.setColor(java.awt.Color.RED)
        graphics.fillRect(0, 0, 10, 10)
        graphics.dispose()

        val jpeg = jpegWithExifOrientation(jpegBytes(source), orientation = 6)
        val normalized = ImageNormalizer.normalizeToPNG(jpeg, maxDimension = 100).toOption.get
        val image = ImageIO.read(new ByteArrayInputStream(normalized.pngBytes))
        val pixel = image.getRGB(18, 2)
        val red = (pixel >> 16) & 0xff
        val green = (pixel >> 8) & 0xff
        val blue = pixel & 0xff

        assert((image.getWidth, image.getHeight) == ((20, 40)))
        assert(red > green + 20 && red > blue + 20,
            f"top-left red content must rotate to the top-right, got rgb($red,$green,$blue)")
    }

    test("transparent PNG pixels flatten onto white when scaling") {
        val source = new BufferedImage(3000, 1000, BufferedImage.TYPE_INT_ARGB)
        val graphics = source.createGraphics()
        graphics.setColor(java.awt.Color.BLACK)
        graphics.fillRect(1500, 0, 1500, 1000)
        graphics.dispose()
        val encoded = new ByteArrayOutputStream()
        ImageIO.write(source, "PNG", encoded)

        val normalized = ImageNormalizer.normalizeToPNG(encoded.toByteArray, maxDimension = 1200).toOption.get
        val image = ImageIO.read(new ByteArrayInputStream(normalized.pngBytes))

        assert((image.getWidth, image.getHeight) == ((1200, 400)))
        assert((image.getRGB(10, 10) & 0xffffff) == 0xffffff,
            "transparent source pixels must flatten onto white rather than black")
    }

    test("small transparent PNG pixels flatten onto white even without scaling") {
        val source = new BufferedImage(20, 20, BufferedImage.TYPE_INT_ARGB)
        val encoded = new ByteArrayOutputStream()
        ImageIO.write(source, "PNG", encoded)

        val normalized = ImageNormalizer.normalizeToPNG(encoded.toByteArray, maxDimension = 1200).toOption.get
        val image = ImageIO.read(new ByteArrayInputStream(normalized.pngBytes))

        assert((image.getRGB(10, 10) & 0xffffff) == 0xffffff,
            "transparent pixels must use a white document background even when no resize is needed")
    }

    test("normalization re-encodes as PNG and scales longest side from the original") {
        val source = pngBytes(3000, 1000)
        val normalized = ImageNormalizer.normalizeToPNG(source, maxDimension = 1200).toOption.get
        val image = ImageIO.read(new ByteArrayInputStream(normalized.pngBytes))

        assert((image.getWidth, image.getHeight) == ((1200, 400)))
        assert(normalized.maxDimension == 1200)
        assert(pngBytes(1, 1).take(8).sameElements(normalized.pngBytes.take(8)), "output must be PNG-encoded")
    }

    test("source byte cap rejects oversized images before decode") {
        val oversized = new Array[Byte](ImageNormalizer.MaxImageBytes.toInt + 1)
        val result = ImageNormalizer.normalizeToPNG(oversized, maxDimension = 1200)

        assert(result.isLeft)
        assert(result.left.toOption.get.contains("10 MB"))
    }

    test("metadata pixel cap rejects decompression-bomb dimensions before decode") {
        val bombHeaders = pngHeaderOnly(width = 8000, height = 7000)
        val result = ImageNormalizer.normalizeToPNG(bombHeaders, maxDimension = 1200)

        assert(result.isLeft, "a 56 MP image must be rejected before full decode")
        assert(result.left.toOption.get.contains("megapixel"))
    }

    test("WebP source bytes decode through the ImageIO plugin") {
        val webp = Base64.getDecoder.decode(
            "UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA"
        )
        val normalized = ImageNormalizer.normalizeToPNG(webp, maxDimension = 100)

        assert(normalized.isRight, s"WebP normalization failed: ${normalized.left.toOption.getOrElse("")}")
        val image = ImageIO.read(new ByteArrayInputStream(normalized.toOption.get.pngBytes))
        assert((image.getWidth, image.getHeight) == ((1, 1)))
    }

    test("extension and MIME detection cover the supported image formats") {
        assert(ImageNormalizer.hasImageExtension("notes.PNG"))
        assert(ImageNormalizer.hasImageExtension("photo.jpeg"))
        assert(ImageNormalizer.hasImageExtension("scan.tiff"))
        assert(!ImageNormalizer.hasImageExtension("document.pdf"))
        assert(ImageNormalizer.extensionForMime("image/jpeg; charset=binary").contains("jpg"))
        assert(ImageNormalizer.extensionForMime("image/webp").contains("webp"))
        assert(ImageNormalizer.extensionForMime("text/html").isEmpty)
    }

    test("shared resize helper preserves small PNGs and downscales large PNGs") {
        val small = pngBytes(100, 80)
        assert(ImageNormalizer.resizeToMaxDimension(small, 1200).sameElements(small))

        val large = pngBytes(2400, 1200)
        val resized = ImageNormalizer.resizeToMaxDimension(large, 1200)
        val image = ImageIO.read(new ByteArrayInputStream(resized))
        assert((image.getWidth, image.getHeight) == ((1200, 600)))
    }

    /** Creates a solid-color test image. */
    private def sourceImage(width: Int, height: Int): BufferedImage =
    {
        val image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        graphics.setColor(java.awt.Color.WHITE)
        graphics.fillRect(0, 0, width, height)
        graphics.setColor(java.awt.Color.RED)
        graphics.fillRect(0, 0, 1, 1)
        graphics.dispose()
        image
    }

    /** Encodes a newly created test image as PNG. */
    private def pngBytes(width: Int, height: Int): Array[Byte] =
    {
        val output = new ByteArrayOutputStream()
        ImageIO.write(sourceImage(width, height), "PNG", output)
        output.toByteArray
    }

    /** Encodes a test image as JPEG. */
    private def jpegBytes(image: BufferedImage): Array[Byte] =
    {
        val output = new ByteArrayOutputStream()
        ImageIO.write(image, "JPEG", output)
        output.toByteArray
    }

    /** Inserts a minimal little-endian EXIF orientation segment into a JPEG. */
    private def jpegWithExifOrientation(jpeg: Array[Byte], orientation: Int): Array[Byte] =
    {
        val tiff = ByteBuffer.allocate(26).order(ByteOrder.LITTLE_ENDIAN)
        tiff.put('I'.toByte).put('I'.toByte)
        tiff.putShort(42)
        tiff.putInt(8)
        tiff.putShort(1)
        tiff.putShort(0x0112.toShort)
        tiff.putShort(3)
        tiff.putInt(1)
        tiff.putShort(orientation.toShort)
        tiff.putShort(0)
        tiff.putInt(0)

        val exifPayload = "Exif\u0000\u0000".getBytes(java.nio.charset.StandardCharsets.US_ASCII) ++ tiff.array()
        val segment = ByteBuffer.allocate(4 + exifPayload.length).order(ByteOrder.BIG_ENDIAN)
        segment.put(0xff.toByte).put(0xe1.toByte)
        segment.putShort((exifPayload.length + 2).toShort)
        segment.put(exifPayload)

        jpeg.take(2) ++ segment.array() ++ jpeg.drop(2)
    }

    /** Builds a PNG signature, IHDR, and IEND without pixel data for metadata-only cap tests. */
    private def pngHeaderOnly(width: Int, height: Int): Array[Byte] =
    {
        val signature = Array[Byte](0x89.toByte, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        val ihdrData = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
        ihdrData.putInt(width)
        ihdrData.putInt(height)
        ihdrData.put(8.toByte)
        ihdrData.put(2.toByte)
        ihdrData.put(0.toByte)
        ihdrData.put(0.toByte)
        ihdrData.put(0.toByte)
        signature ++ pngChunk("IHDR", ihdrData.array()) ++ pngChunk("IEND", Array.emptyByteArray)
    }

    /** Builds one CRC-valid PNG chunk. */
    private def pngChunk(kind: String, data: Array[Byte]): Array[Byte] =
    {
        val kindBytes = kind.getBytes(java.nio.charset.StandardCharsets.US_ASCII)
        val crc = new CRC32()
        crc.update(kindBytes)
        crc.update(data)
        val out = ByteBuffer.allocate(12 + data.length).order(ByteOrder.BIG_ENDIAN)
        out.putInt(data.length)
        out.put(kindBytes)
        out.put(data)
        out.putInt(crc.getValue.toInt)
        out.array()
    }
}
