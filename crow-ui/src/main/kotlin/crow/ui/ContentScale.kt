package crow.ui

/** How an image fits inside its measured content box (RFC §11.2, IMAGE-V2.md §3.4). */
public enum class ContentScale(internal val value: Int) {
    /** Whole image, as large as fits, centered (may letterbox). */
    Fit(0),

    /** Fills the box, cropping what overflows, centered. */
    Crop(1),

    /** Stretched to the box (aspect ratio not kept). */
    FillBounds(2),

    /** Like [Fit], but never scaled up. */
    Inside(3),

    /** Native 1:1 pixel dimensions, centered without scaling (clipped to the box if larger). */
    None(4),
}
