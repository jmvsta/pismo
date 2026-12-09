/** The only image types the app accepts -- must match ALLOWED_MIME_TYPES in back's ImageServiceImpl. */
export const ACCEPTED_IMAGE_TYPES = ['image/jpeg', 'image/png', 'image/gif', 'image/webp'] as const

/** For `<input type="file" accept={IMAGE_ACCEPT}>`. Only filters the picker -- users can still pick any file. */
export const IMAGE_ACCEPT = ACCEPTED_IMAGE_TYPES.join(', ')

export function isAcceptedImage(file: File): boolean {
  return (ACCEPTED_IMAGE_TYPES as readonly string[]).includes(file.type)
}

export class UnsupportedImageError extends Error {
  constructor(fileName: string) {
    super(`"${fileName}" is not a supported image. Please choose a JPEG, PNG, GIF or WebP photo.`)
    this.name = 'UnsupportedImageError'
  }
}

export interface PreparedImage {
  mimeType: string
  imageBase64: string
}

interface PrepareImageOptions {
  /** Longest side, in pixels, the uploaded image is scaled down to. */
  maxSide: number
  quality?: number
}

function readAsBase64(blob: Blob): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve((reader.result as string).split(',')[1] ?? '')
    reader.onerror = () => reject(reader.error)
    reader.readAsDataURL(blob)
  })
}

async function asIs(file: File): Promise<PreparedImage> {
  return { mimeType: file.type, imageBase64: await readAsBase64(file) }
}

/**
 * Turns a picked photo into something that uploads reliably: scaled so its longest side is at
 * most `maxSide`, with the phone's rotation (EXIF) applied, and re-encoded. Every image is
 * re-encoded, even small ones, because that is what drops its metadata -- phone photos carry
 * EXIF with the GPS location they were taken at. JPEGs stay JPEG; PNG/WebP are re-encoded as
 * WebP so transparency survives. GIFs (which may be animated) are left alone, and if the image
 * can't be decoded in the browser the original is sent unchanged so the server can accept or
 * reject it as before. Anything that isn't one of ACCEPTED_IMAGE_TYPES is refused up front
 * with an UnsupportedImageError.
 */
export async function prepareImageForUpload(file: File, { maxSide, quality = 0.85 }: PrepareImageOptions): Promise<PreparedImage> {
  if (!isAcceptedImage(file)) throw new UnsupportedImageError(file.name)
  if (file.type === 'image/gif') return asIs(file)
  try {
    const bitmap = await createImageBitmap(file, { imageOrientation: 'from-image' })
    const scale = Math.min(1, maxSide / Math.max(bitmap.width, bitmap.height))
    const canvas = document.createElement('canvas')
    canvas.width = Math.max(1, Math.round(bitmap.width * scale))
    canvas.height = Math.max(1, Math.round(bitmap.height * scale))
    const context = canvas.getContext('2d')
    if (!context) return asIs(file)
    context.drawImage(bitmap, 0, 0, canvas.width, canvas.height)
    bitmap.close()
    const outputType = file.type === 'image/jpeg' ? 'image/jpeg' : 'image/webp'
    const blob = await new Promise<Blob | null>((resolve) => canvas.toBlob(resolve, outputType, quality))
    // No falling back to the original when the re-encode comes out bigger: that would send
    // the EXIF (location) along with it.
    if (!blob) return asIs(file)
    return { mimeType: blob.type, imageBase64: await readAsBase64(blob) }
  } catch {
    return asIs(file)
  }
}
