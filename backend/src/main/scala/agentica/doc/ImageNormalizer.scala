package agentica.doc

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import scala.util.control.NonFatal

/**
 *  A source image normalized for vision-model input.
 *  @param pngBytes     Re-encoded PNG bytes after EXIF orientation and resizing.
 *  @param width        Final pixel width.
 *  @param height       Final pixel height.
 *  @param maxDimension Requested longest-side cap in pixels.
 */
case class NormalizedImage(
    pngBytes:     Array[Byte],
    width:        Int,
    height:       Int,
    maxDimension: Int
)

/**
 *  Shared image inspection, EXIF-orientation, resizing, and format detection.
 *
 *  Workspace images are bounded before full decode: a byte cap rejects very
 *  large source files and metadata dimensions reject decompression-bomb-style
 *  pixel counts before [[ImageIO.read]] allocates the raster. Orientation is
 *  applied before scaling, and scaling always starts from the decoded original
 *  rather than an already-resized intermediate.
 */
object ImageNormalizer
{
    /** Maximum workspace source-image size accepted for transcription. */
    val MaxImageBytes: Long = 10L * 1024L * 1024L

    /** Maximum decoded pixel count accepted before full image decoding. */
    val MaxDecodedPixels: Long = 50_000_000L

    /** Supported image file extensions, without dots. */
    val ImageExtensions: Set[String] = Set("png", "jpg", "jpeg", "webp", "gif", "bmp", "tif", "tiff")

    /** Supported image MIME types. */
    val ImageMimeTypes: Map[String, String] = Map(
        "image/png"  -> "png",
        "image/jpeg" -> "jpg",
        "image/webp" -> "webp",
        "image/gif"  -> "gif",
        "image/bmp"  -> "bmp",
        "image/tiff" -> "tiff"
    )

    /**
     *  Reports whether a filename has a supported image extension.
     *  @param name  Filename or path string.
     *  @return      `true` for PNG, JPEG, WebP, GIF, BMP, and TIFF names.
     */
    def hasImageExtension(name: String): Boolean =
    {
        val lower = Option(name).getOrElse("").toLowerCase(java.util.Locale.ROOT)
        val dot   = lower.lastIndexOf('.')
        dot >= 0 && dot < lower.length - 1 && ImageExtensions.contains(lower.substring(dot + 1))
    }

    /**
     *  Returns the canonical file extension for a supported image MIME type.
     *  @param contentType  Content-Type value, optionally including parameters.
     *  @return             Canonical extension such as `jpg`, when supported.
     */
    def extensionForMime(contentType: String): Option[String] =
    {
        val mediaType = Option(contentType).getOrElse("").split(";").headOption.getOrElse("").trim
            .toLowerCase(java.util.Locale.ROOT)
        ImageMimeTypes.get(mediaType)
    }

    /**
     *  Normalizes source image bytes for a vision call. The source is rejected
     *  before decode when it exceeds [[MaxImageBytes]] or metadata-reported
     *  dimensions exceed [[MaxDecodedPixels]]. EXIF orientation is applied,
     *  the longest side is reduced to `maxDimension` when needed, and the
     *  result is always re-encoded as PNG.
     *
     *  @param sourceBytes   Original encoded image bytes.
     *  @param maxDimension  Maximum final width or height in pixels.
     *  @return              Normalized PNG payload or a user-safe error.
     */
    def normalizeToPNG(sourceBytes: Array[Byte], maxDimension: Int): Either[String, NormalizedImage] =
    {
        if (sourceBytes == null || sourceBytes.isEmpty) Left("Image is empty or unreadable")
        else if (sourceBytes.length.toLong > MaxImageBytes)
        {
            Left(s"Image exceeds the ${MaxImageBytes / (1024 * 1024)} MB size limit")
        }
        else
        {
            dimensions(sourceBytes) match
            {
                case None => Left("Image is unreadable or uses an unsupported encoding")
                case Some((width, height)) if width.toLong * height.toLong > MaxDecodedPixels =>
                    Left(s"Image exceeds the ${MaxDecodedPixels / 1_000_000} megapixel decoded-size limit")
                case Some(_) =>
                    try
                    {
                        val decoded = ImageIO.read(new ByteArrayInputStream(sourceBytes))
                        if (decoded == null) Left("Image is unreadable or uses an unsupported encoding")
                        else
                        {
                            val oriented  = applyOrientation(decoded, exifOrientation(sourceBytes))
                            val scaled    = scaleToMaxDimension(oriented, maxDimension)
                            val flattened = flattenAlphaOntoWhite(scaled)
                            Right(NormalizedImage(writePNG(flattened), flattened.getWidth, flattened.getHeight, maxDimension))
                        }
                    }
                    catch
                    {
                        case NonFatal(error) =>
                            Left("Image is unreadable or uses an unsupported encoding: " +
                                Option(error.getMessage).getOrElse(error.getClass.getSimpleName).take(120))
                    }
            }
        }
    }

    /**
     *  Downscales a PNG image so its longest side does not exceed `maxDimension`,
     *  preserving aspect ratio. Images already within the limit are returned
     *  unchanged. This is shared by rendered document pages and source-image
     *  normalization; unlike [[normalizeToPNG]] it assumes already-trusted PNG
     *  renderer output and applies no source byte or pixel-count caps.
     *
     *  @param pngBytes      Source PNG image bytes.
     *  @param maxDimension  Maximum allowed width/height in pixels.
     *  @return              Resized PNG image bytes, or the original if already small enough.
     *  @throws java.io.IOException when the PNG cannot be decoded or encoded.
     */
    def resizeToMaxDimension(pngBytes: Array[Byte], maxDimension: Int): Array[Byte] =
    {
        val original = ImageIO.read(new ByteArrayInputStream(pngBytes))
        val scaled   = scaleToMaxDimension(original, maxDimension)
        if (scaled eq original) pngBytes else writePNG(scaled)
    }

    /**
     *  Returns the longest side of an encoded image in pixels.
     *  @param imageBytes  Encoded image bytes.
     *  @return            Longest dimension in pixels.
     *  @throws java.io.IOException when the image cannot be decoded.
     */
    def imageLongestSide(imageBytes: Array[Byte]): Int =
    {
        val image = ImageIO.read(new ByteArrayInputStream(imageBytes))
        image.getWidth.max(image.getHeight)
    }

    /**
     *  Reads image dimensions through the ImageIO metadata path without
     *  allocating a decoded raster.
     *  @param bytes  Encoded image bytes.
     *  @return       Width and height when a reader recognizes the encoding.
     */
    private def dimensions(bytes: Array[Byte]): Option[(Int, Int)] =
    {
        val input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))
        try
        {
            val readers = ImageIO.getImageReaders(input)
            if (!readers.hasNext) None
            else
            {
                val reader = readers.next()
                try
                {
                    input.seek(0)
                    reader.setInput(input, true, true)
                    val width  = reader.getWidth(0)
                    val height = reader.getHeight(0)
                    if (width > 0 && height > 0) Some((width, height)) else None
                }
                finally reader.dispose()
            }
        }
        catch
        {
            case NonFatal(_) => None
        }
        finally input.close()
    }

    /**
     *  Scales a decoded image when its longest side exceeds `maxDimension`.
     *  @param original      Decoded source image.
     *  @param maxDimension  Maximum final width or height.
     *  @return              Original image when small enough, otherwise a resized image.
     */
    private def scaleToMaxDimension(original: BufferedImage, maxDimension: Int): BufferedImage =
    {
        val width   = original.getWidth
        val height  = original.getHeight
        val longest = width.max(height)
        if (longest <= maxDimension) original
        else
        {
            val scale     = maxDimension.toDouble / longest
            val newWidth  = (width * scale).round.toInt.max(1)
            val newHeight = (height * scale).round.toInt.max(1)
            val resized   = new BufferedImage(newWidth, newHeight, BufferedImage.TYPE_INT_RGB)
            val graphics  = resized.createGraphics()
            graphics.setRenderingHint(
                java.awt.RenderingHints.KEY_INTERPOLATION,
                java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR
            )
            graphics.setColor(java.awt.Color.WHITE)
            graphics.fillRect(0, 0, newWidth, newHeight)
            graphics.drawImage(original, 0, 0, newWidth, newHeight, null)
            graphics.dispose()
            resized
        }
    }

    /**
     *  Flattens alpha-bearing document imagery onto white. Vision/document
     *  renderers commonly composite transparency against black or ignore alpha;
     *  white is the safer paper-like background for handwriting and print.
     *  Opaque images are returned unchanged to avoid another full raster copy.
     *
     *  @param image  Decoded image after orientation/scaling.
     *  @return       RGB image flattened onto white, or the original opaque image.
     */
    private def flattenAlphaOntoWhite(image: BufferedImage): BufferedImage =
    {
        if (!image.getColorModel.hasAlpha) image
        else
        {
            val flattened = new BufferedImage(image.getWidth, image.getHeight, BufferedImage.TYPE_INT_RGB)
            val graphics  = flattened.createGraphics()
            graphics.setColor(java.awt.Color.WHITE)
            graphics.fillRect(0, 0, flattened.getWidth, flattened.getHeight)
            graphics.drawImage(image, 0, 0, null)
            graphics.dispose()
            flattened
        }
    }

    /**
     *  Encodes a decoded image as PNG bytes.
     *  @param image  Decoded image.
     *  @return       PNG encoding.
     */
    private def writePNG(image: BufferedImage): Array[Byte] =
    {
        val output = new ByteArrayOutputStream()
        ImageIO.write(image, "PNG", output)
        output.toByteArray
    }

    /**
     *  Applies the EXIF orientation transform with one affine raster pass.
     *  Transparent source pixels are flattened onto white because the vision
     *  input is document imagery rather than alpha-composited artwork.
     *  Orientations 5 through 8 transpose width and height; unknown or absent
     *  orientations leave the decoded image unchanged.
     *  @param image        Decoded image in file orientation.
     *  @param orientation  EXIF orientation value, normally 1-8.
     *  @return             Visually oriented image.
     */
    private def applyOrientation(image: BufferedImage, orientation: Int): BufferedImage =
    {
        if (orientation < 2 || orientation > 8) image
        else
        {
            val width  = image.getWidth
            val height = image.getHeight
            val transpose = orientation >= 5
            val output = new BufferedImage(
                if (transpose) height else width,
                if (transpose) width else height,
                BufferedImage.TYPE_INT_RGB
            )
            val transform = orientation match
            {
                case 2 => new AffineTransform(-1, 0, 0, 1, width, 0)
                case 3 => new AffineTransform(-1, 0, 0, -1, width, height)
                case 4 => new AffineTransform(1, 0, 0, -1, 0, height)
                case 5 => new AffineTransform(0, 1, 1, 0, 0, 0)
                case 6 => new AffineTransform(0, 1, -1, 0, height, 0)
                case 7 => new AffineTransform(0, -1, -1, 0, height, width)
                case 8 => new AffineTransform(0, -1, 1, 0, 0, width)
                case _ => new AffineTransform()
            }
            val graphics = output.createGraphics()
            graphics.setColor(java.awt.Color.WHITE)
            graphics.fillRect(0, 0, output.getWidth, output.getHeight)
            graphics.drawImage(image, transform, null)
            graphics.dispose()
            output
        }
    }

    /**
     *  Extracts the EXIF orientation tag from JPEG EXIF or TIFF-encoded bytes.
     *  @param bytes  Original encoded image bytes.
     *  @return       Orientation value 1-8, or 1 when no valid tag exists.
     */
    private def exifOrientation(bytes: Array[Byte]): Int =
        tiffStart(bytes).flatMap(parseOrientation(bytes, _)).getOrElse(1)

    /**
     *  Finds the byte offset of a TIFF header, either at the start of a TIFF
     *  file or inside a JPEG APP1 EXIF segment.
     *  @param bytes  Original encoded image bytes.
     *  @return       TIFF header offset when present.
     */
    private def tiffStart(bytes: Array[Byte]): Option[Int] =
    {
        if (bytes.length >= 4 &&
            ((bytes(0) == 'I'.toByte && bytes(1) == 'I'.toByte && bytes(2) == 42 && bytes(3) == 0) ||
                (bytes(0) == 'M'.toByte && bytes(1) == 'M'.toByte && bytes(2) == 0 && bytes(3) == 42)))
        {
            Some(0)
        }
        else if (bytes.length < 4 || (bytes(0) & 0xff) != 0xff || (bytes(1) & 0xff) != 0xd8) None
        else
        {
            var position = 2
            var found    = Option.empty[Int]
            while (found.isEmpty && position + 4 <= bytes.length)
            {
                if ((bytes(position) & 0xff) != 0xff) position = bytes.length
                else
                {
                    val marker = bytes(position + 1) & 0xff
                    if (marker == 0xda) position = bytes.length
                    else
                    {
                        val length = bigEndianUInt16(bytes, position + 2)
                        if (length < 2 || position + 2 + length > bytes.length) position = bytes.length
                        else
                        {
                            val payload = position + 4
                            if (marker == 0xe1 && length >= 8 &&
                                bytes(payload) == 'E'.toByte && bytes(payload + 1) == 'x'.toByte &&
                                bytes(payload + 2) == 'i'.toByte && bytes(payload + 3) == 'f'.toByte &&
                                bytes(payload + 4) == 0 && bytes(payload + 5) == 0)
                            {
                                found = Some(payload + 6)
                            }
                            position += 2 + length
                        }
                    }
                }
            }
            found
        }
    }

    /**
     *  Parses orientation tag `0x0112` from the first TIFF image-file directory.
     *  @param bytes      Original image bytes.
     *  @param tiffStart  Offset of the TIFF header.
     *  @return           Orientation value when the tag is present and valid.
     */
    private def parseOrientation(bytes: Array[Byte], tiffStart: Int): Option[Int] =
    {
        if (tiffStart + 8 > bytes.length) None
        else
        {
            val littleEndian = bytes(tiffStart) == 'I'.toByte && bytes(tiffStart + 1) == 'I'.toByte
            val bigEndian    = bytes(tiffStart) == 'M'.toByte && bytes(tiffStart + 1) == 'M'.toByte
            if (!littleEndian && !bigEndian) None
            else
            {
                val magic = readUInt16(bytes, tiffStart + 2, littleEndian)
                val ifdOffset = readUInt32(bytes, tiffStart + 4, littleEndian)
                val ifdStartLong = tiffStart.toLong + ifdOffset.toLong
                if (magic != 42 || ifdOffset < 0 || ifdStartLong < 0 || ifdStartLong + 2 > bytes.length) None
                else
                {
                    val ifdStart = ifdStartLong.toInt
                    val count = readUInt16(bytes, ifdStart, littleEndian)
                    var index = 0
                    var found = Option.empty[Int]
                    while (found.isEmpty && index < count)
                    {
                        val entry = ifdStart + 2 + index * 12
                        if (entry + 12 > bytes.length) index = count
                        else
                        {
                            val tag       = readUInt16(bytes, entry, littleEndian)
                            val fieldType = readUInt16(bytes, entry + 2, littleEndian)
                            val countValue = readUInt32(bytes, entry + 4, littleEndian)
                            if (tag == 0x0112 && fieldType == 3 && countValue >= 1)
                            {
                                val value = readUInt16(bytes, entry + 8, littleEndian)
                                if (value >= 1 && value <= 8) found = Some(value)
                            }
                            index += 1
                        }
                    }
                    found
                }
            }
        }
    }

    /**
     *  Reads an unsigned 16-bit integer with the selected endianness.
     *  @param bytes         Source bytes.
     *  @param offset        Byte offset.
     *  @param littleEndian  Whether bytes are little-endian.
     *  @return              Unsigned integer value.
     */
    private def readUInt16(bytes: Array[Byte], offset: Int, littleEndian: Boolean): Int =
        if (littleEndian) (bytes(offset) & 0xff) | ((bytes(offset + 1) & 0xff) << 8)
        else ((bytes(offset) & 0xff) << 8) | (bytes(offset + 1) & 0xff)

    /**
     *  Reads a big-endian unsigned 16-bit integer.
     *  @param bytes   Source bytes.
     *  @param offset  Byte offset.
     *  @return        Unsigned integer value.
     */
    private def bigEndianUInt16(bytes: Array[Byte], offset: Int): Int =
        ((bytes(offset) & 0xff) << 8) | (bytes(offset + 1) & 0xff)

    /**
     *  Reads an unsigned 32-bit integer as a signed Scala `Int` while preserving
     *  the bit pattern for bounds-safe small TIFF offsets.
     *  @param bytes         Source bytes.
     *  @param offset        Byte offset.
     *  @param littleEndian  Whether bytes are little-endian.
     *  @return              Unsigned integer value when it fits in `Int`; negative otherwise.
     */
    private def readUInt32(bytes: Array[Byte], offset: Int, littleEndian: Boolean): Int =
    {
        if (offset + 4 > bytes.length) -1
        else if (littleEndian)
        {
            (bytes(offset) & 0xff) |
                ((bytes(offset + 1) & 0xff) << 8) |
                ((bytes(offset + 2) & 0xff) << 16) |
                ((bytes(offset + 3) & 0xff) << 24)
        }
        else
        {
            ((bytes(offset) & 0xff) << 24) |
                ((bytes(offset + 1) & 0xff) << 16) |
                ((bytes(offset + 2) & 0xff) << 8) |
                (bytes(offset + 3) & 0xff)
        }
    }
}
