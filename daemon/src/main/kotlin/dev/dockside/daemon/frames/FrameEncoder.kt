package dev.dockside.daemon.frames

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.ImageWriter
import javax.imageio.stream.MemoryCacheImageOutputStream

/**
 * Encodes frames that came without a JPEG (the Android emulator's RGB888, phones' decoded video) for the
 * webview. One per connection: the writer and the buffers are reused, frame after frame.
 */
class FrameEncoder(private val quality: Float = 0.8f) : AutoCloseable {
    private val writer: ImageWriter = ImageIO.getImageWritersByFormatName("jpeg").next()
    private val param: ImageWriteParam = writer.defaultWriteParam.apply {
        compressionMode = ImageWriteParam.MODE_EXPLICIT
        compressionQuality = quality
    }
    private val out = ByteArrayOutputStream(256 * 1024)
    private var opaque: BufferedImage? = null

    fun encode(image: BufferedImage): ByteArray {
        out.reset()
        MemoryCacheImageOutputStream(out).use { stream ->
            writer.output = stream
            writer.write(null, IIOImage(withoutAlpha(image), null, null), param)
            stream.flush()
        }
        return out.toByteArray()
    }

    /** JPEG has no alpha: such images are drawn onto a reused opaque one first. */
    private fun withoutAlpha(image: BufferedImage): BufferedImage {
        if (!image.colorModel.hasAlpha()) return image
        val target = opaque?.takeIf { it.width == image.width && it.height == image.height }
            ?: BufferedImage(image.width, image.height, BufferedImage.TYPE_3BYTE_BGR).also { opaque = it }
        val g = target.createGraphics()
        try {
            g.drawImage(image, 0, 0, null)
        } finally {
            g.dispose()
        }
        return target
    }

    override fun close() = writer.dispose()
}
