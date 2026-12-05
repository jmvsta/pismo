package com.jvmvstv_v.back.image.service

import com.jvmvstv_v.back.common.AuthException
import com.jvmvstv_v.back.image.model.Image
import com.jvmvstv_v.back.image.model.ImageOwnerType
import com.jvmvstv_v.back.image.repository.ImageRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.Base64
import java.util.UUID

private val ALLOWED_MIME_TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
private const val MAX_IMAGE_BYTES = 5 * 1024 * 1024

@Service
class ImageServiceImpl(private val imageRepository: ImageRepository) : ImageService {
    private val logger = LoggerFactory.getLogger(ImageServiceImpl::class.java)

    override fun get(id: UUID): Image? = imageRepository.findById(id)

    override fun store(ownerType: ImageOwnerType, ownerId: UUID, mimeType: String, base64Data: String): Image {
        if (mimeType !in ALLOWED_MIME_TYPES) throw AuthException("Unsupported image type: $mimeType")
        val data = decode(base64Data)
        if (data.size > MAX_IMAGE_BYTES) {
            throw AuthException("Image is too large (max ${MAX_IMAGE_BYTES / (1024 * 1024)}MB)")
        }
        // The declared type is just a string from the client; the bytes decide. Stored (and later
        // served as Content-Type) with the detected type, so a .png renamed to .jpg still works.
        val detectedType = detectImageType(data)
            ?: throw AuthException("Only JPEG, PNG, GIF and WebP images are allowed")
        val image = imageRepository.insert(ownerType, ownerId, detectedType, data)
        logger.info("Stored {} image {} for owner {} ({}, {} bytes)", ownerType, image.id, ownerId, detectedType, data.size)
        return image
    }

    override fun delete(id: UUID) {
        imageRepository.deleteById(id)
        logger.debug("Deleted image {}", id)
    }

    override fun duplicate(id: UUID, ownerId: UUID): UUID {
        val copyId = imageRepository.duplicate(id, ownerId) ?: throw AuthException("Image not found")
        logger.info("Duplicated image {} as {} for owner {}", id, copyId, ownerId)
        return copyId
    }

    private fun decode(base64Data: String): ByteArray =
        try {
            Base64.getDecoder().decode(base64Data)
        } catch (e: IllegalArgumentException) {
            throw AuthException("Image data is not valid base64")
        }
}

private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val JPEG_SIGNATURE = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())

/** Identifies an allowed image format from its magic bytes; null for anything else. */
internal fun detectImageType(data: ByteArray): String? = when {
    data.startsWith(JPEG_SIGNATURE) -> "image/jpeg"
    data.startsWith(PNG_SIGNATURE) -> "image/png"
    data.startsWith("GIF87a".toByteArray()) || data.startsWith("GIF89a".toByteArray()) -> "image/gif"
    data.size >= 12 && data.startsWith("RIFF".toByteArray()) &&
        data.copyOfRange(8, 12).contentEquals("WEBP".toByteArray()) -> "image/webp"
    else -> null
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
