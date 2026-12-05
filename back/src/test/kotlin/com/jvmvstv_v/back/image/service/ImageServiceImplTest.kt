package com.jvmvstv_v.back.image.service

import com.jvmvstv_v.back.common.AuthException
import com.jvmvstv_v.back.image.model.Image
import com.jvmvstv_v.back.image.model.ImageOwnerType
import com.jvmvstv_v.back.image.repository.ImageRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.util.Base64
import java.util.UUID

/** Plain unit test: no Spring context, no database. */
class ImageServiceImplTest {

    private class InMemoryImageRepository : ImageRepository {
        val stored = mutableListOf<Image>()
        override fun findById(id: UUID) = stored.find { it.id == id }
        override fun insert(ownerType: ImageOwnerType, ownerId: UUID, mimeType: String, data: ByteArray) =
            Image(UUID.randomUUID(), ownerType, ownerId, mimeType, data, "now").also { stored += it }
        override fun deleteById(id: UUID) { stored.removeIf { it.id == id } }
        override fun duplicate(sourceId: UUID, ownerId: UUID): UUID? = null
    }

    private val repository = InMemoryImageRepository()
    private val service = ImageServiceImpl(repository)

    companion object {
        private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
        private fun ascii(text: String) = text.toByteArray(Charsets.US_ASCII)

        val JPEG = bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 0x10) + ascii("JFIF")
        val PNG = bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D)
        val GIF87 = ascii("GIF87a") + bytes(1, 0, 1, 0)
        val GIF89 = ascii("GIF89a") + bytes(1, 0, 1, 0)
        val WEBP = ascii("RIFF") + bytes(0x24, 0, 0, 0) + ascii("WEBPVP8 ")

        @JvmStatic
        fun images() = listOf(
            arrayOf("image/jpeg", JPEG),
            arrayOf("image/png", PNG),
            arrayOf("image/gif", GIF87),
            arrayOf("image/gif", GIF89),
            arrayOf("image/webp", WEBP),
        )

        @JvmStatic
        fun nonImages() = listOf(
            arrayOf("PDF", ascii("%PDF-1.7\n")),
            arrayOf("ZIP / docx", bytes(0x50, 0x4B, 0x03, 0x04, 0x14, 0)),
            arrayOf("HTML", ascii("<html><script>alert(1)</script></html>")),
            arrayOf("SVG", ascii("<svg xmlns=\"http://www.w3.org/2000/svg\"/>")),
            arrayOf("RIFF but WAV", ascii("RIFF") + bytes(0x24, 0, 0, 0) + ascii("WAVEfmt ")),
            arrayOf("truncated PNG", bytes(0x89, 0x50, 0x4E)),
            arrayOf("empty", ByteArray(0)),
        )
    }

    private fun base64(data: ByteArray) = Base64.getEncoder().encodeToString(data)

    @ParameterizedTest(name = "{0}")
    @MethodSource("images")
    fun `accepts every allowed image format`(type: String, data: ByteArray) {
        val image = service.store(ImageOwnerType.FORUM_POST_PHOTO, UUID.randomUUID(), type, base64(data))

        assertThat(image.mimeType).isEqualTo(type)
        assertThat(repository.stored).hasSize(1)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nonImages")
    fun `rejects non-image bytes even when declared as an image`(label: String, data: ByteArray) {
        val ex = assertThrows<AuthException> {
            service.store(ImageOwnerType.FORUM_POST_PHOTO, UUID.randomUUID(), "image/png", base64(data))
        }

        assertThat(ex.message).isEqualTo("Only JPEG, PNG, GIF and WebP images are allowed")
        assertThat(repository.stored).isEmpty()
    }

    @Test
    fun `rejects a type outside the allow-list before looking at the bytes`() {
        assertThrows<AuthException> {
            service.store(ImageOwnerType.FORUM_POST_PHOTO, UUID.randomUUID(), "application/pdf", base64(PNG))
        }
        assertThat(repository.stored).isEmpty()
    }

    @Test
    fun `stores the detected type, not the declared one, so a renamed file is served correctly`() {
        val image = service.store(ImageOwnerType.USER_AVATAR, UUID.randomUUID(), "image/jpeg", base64(PNG))

        assertThat(image.mimeType).isEqualTo("image/png")
    }
}
