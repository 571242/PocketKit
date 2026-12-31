package cn.xianhua.pocketkit.media;

import org.junit.Test;

import cn.xianhua.pocketkit.media.video.VideoEditSpec;
import cn.xianhua.pocketkit.media.video.VideoTransformMath;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class VideoTransformMathTest {

    @Test
    public void computeOutputDimensionsBakesRotationCropAndEvenSnapping() {
        // Portrait 1920x1080 raw sensor rotated 90 deg -> upright 1080x1920
        int[] portrait = VideoTransformMath.computeOutputDimensions(
                1920, 1080, 90, VideoEditSpec.CropRect.FULL, 0);
        assertArrayEquals(new int[]{1080, 1920}, portrait);

        // Downscale 1920x1080 to 720p (long edge 1280)
        int[] scaled = VideoTransformMath.computeOutputDimensions(
                1920, 1080, 0, VideoEditSpec.CropRect.FULL, 2);
        assertArrayEquals(new int[]{1280, 720}, scaled);

        // Crop portrait 1080x1920 to 16:9 centered -> 1080 x 608 (even)
        VideoEditSpec.CropRect crop16x9 = VideoEditSpec.CropRect.centerAspect(1080, 1920, 16f / 9f);
        int[] cropped = VideoTransformMath.computeOutputDimensions(1920, 1080, 90, crop16x9, 0);
        assertEquals(0, cropped[0] % 2);
        assertEquals(0, cropped[1] % 2);
        assertEquals(1080, cropped[0]);
        assertEquals(608, cropped[1]);
    }

    @Test
    public void textureMatrixMapsCropFlipAndRotationAccurately() {
        // Crop to right-top quadrant: left=0.5, top=0.0, right=1.0, bottom=0.5
        VideoEditSpec.CropRect topRight = new VideoEditSpec.CropRect(0.5f, 0.0f, 1.0f, 0.5f);
        float[] mCrop = VideoTransformMath.buildTextureTransformMatrix(topRight, 0, false, false);

        // Output UV (0, 0) [bottom-left] -> (0.5, 0.5)
        float[] bl = VideoTransformMath.transformPoint2D(mCrop, 0f, 0f);
        assertEquals(0.5f, bl[0], 1e-4f);
        assertEquals(0.5f, bl[1], 1e-4f);

        // Output UV (1, 1) [top-right] -> (1.0, 1.0)
        float[] tr = VideoTransformMath.transformPoint2D(mCrop, 1f, 1f);
        assertEquals(1.0f, tr[0], 1e-4f);
        assertEquals(1.0f, tr[1], 1e-4f);

        // Horizontal flip maps u=0 -> u=1 and u=1 -> u=0
        float[] mFlipH = VideoTransformMath.buildTextureTransformMatrix(
                VideoEditSpec.CropRect.FULL, 0, true, false);
        float[] fh0 = VideoTransformMath.transformPoint2D(mFlipH, 0f, 0.25f);
        assertEquals(1f, fh0[0], 1e-4f);
        assertEquals(0.25f, fh0[1], 1e-4f);

        // 90-degree clockwise rotation maps output top-left (0, 1) to source bottom-left (0, 0)
        float[] mRot90 = VideoTransformMath.buildTextureTransformMatrix(
                VideoEditSpec.CropRect.FULL, 90, false, false);
        float[] r90tl = VideoTransformMath.transformPoint2D(mRot90, 0f, 1f);
        assertEquals(0f, r90tl[0], 1e-4f);
        assertEquals(0f, r90tl[1], 1e-4f);

        // 180-degree rotation maps (0, 0) -> (1, 1)
        float[] mRot180 = VideoTransformMath.buildTextureTransformMatrix(
                VideoEditSpec.CropRect.FULL, 180, false, false);
        float[] r180 = VideoTransformMath.transformPoint2D(mRot180, 0f, 0f);
        assertEquals(1f, r180[0], 1e-4f);
        assertEquals(1f, r180[1], 1e-4f);
    }
}
