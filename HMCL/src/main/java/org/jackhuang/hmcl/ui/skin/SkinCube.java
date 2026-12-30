package org.jackhuang.hmcl.ui.skin;

import javafx.scene.shape.Mesh;
import javafx.scene.shape.MeshView;
import javafx.scene.shape.TriangleMesh;

import org.jetbrains.annotations.Unmodifiable;

/// A textured cuboid representing a player model part.
public class SkinCube extends MeshView {

    /// A double-sided mesh with sharp edges between adjacent faces.
    public static class Model extends TriangleMesh {

        /// Maps the cuboid to the specified region of a skin or cape texture.
        public Model(float width, float height, float depth, float scaleX, float scaleY, float startX, float startY, boolean isSlim) {
            getPoints().addAll(createPoints(width, height, depth));
            getTexCoords().addAll(createTexCoords(width, height, depth, scaleX, scaleY, startX, startY, isSlim));
            getFaces().addAll(createFaces());

            // Group zero keeps normals separate even where triangles share vertices.
            getFaceSmoothingGroups().setAll(new int[getFaces().size() / getFaceElementSize()]);
        }

        /// Returns the eight corners of a cuboid centered at the origin.
        public static float[] createPoints(float width, float height, float depth) {
            width /= 2F;
            height /= 2F;
            depth /= 2F;
            return new float[]{
                    -width, -height, +depth, // P0
                    +width, -height, +depth, // P1
                    -width, +height, +depth, // P2
                    +width, +height, +depth, // P3
                    -width, -height, -depth, // P4
                    +width, -height, -depth, // P5
                    -width, +height, -depth, // P6
                    +width, +height, -depth  // P7
            };
        }

        public static float[] createTexCoords(float width, float height, float depth, float scaleX, float scaleY,
                float startX, float startY, boolean isSlim) {
            float x = (width + depth) * 2, y = height + depth, half_width = width / x * scaleX, half_depth = depth / x * scaleX,
                    top_x = depth / x * scaleX + startX, top_y = startY, arm4 = half_width,
                    bottom_x = startX, middle_y = depth / y * scaleY + top_y, bottom_y = scaleY + top_y;
            return new float[]{
                    top_x, top_y,                                    // T0  ---
                    top_x + half_width, top_y,                       // T1   |
                    top_x + half_width * 2, top_y,                   // T2  ---
                    bottom_x, middle_y,                              // T3  ---
                    bottom_x + half_depth, middle_y,                 // T4   |
                    bottom_x + half_depth + half_width, middle_y,    // T5   |
                    bottom_x + scaleX - arm4, middle_y,              // T6   |
                    bottom_x + scaleX, middle_y,                     // T7  ---
                    bottom_x, bottom_y,                              // T8  ---
                    bottom_x + half_depth, bottom_y,                 // T9   |
                    bottom_x + half_depth + half_width, bottom_y,    // T10  |
                    bottom_x + scaleX - arm4, bottom_y,              // T11  |
                    bottom_x + scaleX, bottom_y                      // T12 ---
            };
        }

        /// Returns point and texture index pairs for both windings of each triangle.
        public static int[] createFaces() {
            int @Unmodifiable [] faces = {
                    // TOP
                    5, 0, 4, 1, 0, 5,
                    5, 0, 0, 5, 1, 4,
                    // RIGHT
                    5, 3, 1, 4, 3, 9,
                    5, 3, 3, 9, 7, 8,
                    // FRONT
                    1, 4, 0, 5, 2, 10,
                    1, 4, 2, 10, 3, 9,
                    // LEFT
                    0, 5, 4, 6, 6, 11,
                    0, 5, 6, 11, 2, 10,
                    // BACK
                    4, 6, 5, 7, 7, 12,
                    4, 6, 7, 12, 6, 11,
                    // BOTTOM
                    3, 5, 2, 6, 6, 2,
                    3, 5, 6, 2, 7, 1
            };

            // Reverse the winding while preserving each point's texture index.
            int[] copy = faces.clone();

            for (int i = 0, mid = copy.length >> 1, j = copy.length - 1; i < mid; i++, j--) {
                int tmp = copy[i];
                copy[i] = copy[j];
                copy[j] = tmp;
            }

            for (int i = 0; i < copy.length; i += 2) {
                int tmp = copy[i];
                copy[i] = copy[i + 1];
                copy[i + 1] = tmp;
            }

            int[] result = new int[faces.length + copy.length];
            System.arraycopy(faces, 0, result, 0, faces.length);
            System.arraycopy(copy, 0, result, faces.length, copy.length);
            return result;
        }

    }

    private double width, height, depth;
    private boolean isSlim;
    private Mesh model;

    public SkinCube(float width, float height, float depth, float scaleX, float scaleY, float startX, float startY, float enlarge, boolean isSlim) {
        this.width = width;
        this.height = height;
        this.depth = depth;
        this.isSlim = isSlim;
        setMesh(model = new Model(width + enlarge, height + enlarge, depth + enlarge, scaleX, scaleY, startX, startY, isSlim));
    }

    public void setWidth(double width) {
        this.width = width;
    }

    public double getWidth() {
        return width;
    }

    public void setHeight(double height) {
        this.height = height;
    }

    public double getHeight() {
        return height;
    }

    public void setDepth(double depth) {
        this.depth = depth;
    }

    public double getDepth() {
        return depth;
    }

    public boolean isSlim() {
        return isSlim;
    }

    public Mesh getModel() {
        return model;
    }

    public void setModel(Mesh model) {
        this.model = model;
        setMesh(model);
    }

}
