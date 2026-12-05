package com.jvmvstv_v.back.about.repository

import com.jvmvstv_v.back.about.model.AboutPage
import com.jvmvstv_v.back.about.model.AboutPageBlock
import com.jvmvstv_v.back.about.model.AboutPageBlockAlign
import com.jvmvstv_v.back.about.model.AboutPageBlockType
import com.jvmvstv_v.back.about.model.AboutPageLanguage
import com.jvmvstv_v.back.about.model.AboutPageMoveDirection
import java.util.UUID

interface AboutRepository {
    fun find(): AboutPage
    fun lockPage()
    fun addCanvas(id: UUID): AboutPage
    fun moveCanvas(id: UUID, direction: AboutPageMoveDirection): AboutPage
    fun updateCanvasHeight(id: UUID, height: Double): AboutPage
    fun updateCanvasRounded(id: UUID, rounded: Boolean): AboutPage
    fun updateCanvasBordered(id: UUID, bordered: Boolean): AboutPage
    fun setCanvasBackground(id: UUID, imageId: UUID?): UUID?
    fun removeCanvas(id: UUID): List<UUID>
    fun addTextBlock(id: UUID, canvasId: UUID, text: String, x: Double, y: Double, width: Double, height: Double): AboutPage
    fun addPhotoBlock(id: UUID, canvasId: UUID, imageId: UUID, x: Double, y: Double, width: Double, height: Double): AboutPage
    fun addButtonBlock(
        id: UUID,
        canvasId: UUID,
        text: String,
        linkUrl: String,
        x: Double,
        y: Double,
        width: Double,
        height: Double,
    ): AboutPage
    fun addGalleryBlock(
        id: UUID,
        canvasId: UUID,
        x: Double,
        y: Double,
        width: Double,
        height: Double,
        slideIntervalSeconds: Double,
    ): AboutPage
    fun countGalleryPhotos(blockId: UUID): Int
    fun addGalleryPhoto(blockId: UUID, imageId: UUID): AboutPage
    fun removeGalleryPhoto(blockId: UUID, imageId: UUID): UUID?
    fun updateGalleryInterval(id: UUID, slideIntervalSeconds: Double): AboutPage
    fun copyBlock(
        id: UUID,
        canvasId: UUID,
        source: AboutPageBlock,
        x: Double,
        y: Double,
        imageId: UUID?,
        galleryImageIds: List<UUID>,
    ): AboutPage
    fun updateBlockLayout(id: UUID, x: Double, y: Double, width: Double, height: Double): AboutPage
    fun updateBlockAlign(id: UUID, align: AboutPageBlockAlign): AboutPage
    fun updateBlockRounded(id: UUID, rounded: Boolean): AboutPage
    fun updateBlockHighlighted(id: UUID, highlighted: Boolean): AboutPage
    fun updateBlockFont(id: UUID, fontSize: Double?, fontFamily: String?): AboutPage
    fun updateBlockIcon(id: UUID, icon: String?): AboutPage
    fun findBlockType(id: UUID): AboutPageBlockType?
    fun updateBlockLayer(id: UUID, layer: Int): AboutPage
    fun updateBlockText(id: UUID, text: String, language: AboutPageLanguage): AboutPage
    fun updateBlockLink(id: UUID, linkUrl: String): AboutPage
    fun removeBlock(id: UUID): List<UUID>
}
