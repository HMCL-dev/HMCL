package org.jackhuang.hmcl.ui.skin;

import javafx.scene.shape.Mesh;
import javafx.scene.shape.MeshView;
import javafx.scene.shape.TriangleMesh;

public class SkinCube extends MeshView {

    public static class Model extends TriangleMesh {

        // Per Face Vertex Index (Top,Right,Front,Left,Back,Bottom)
        private static final int[][] FACE_VERTICES = {
                {5, 4, 0, 1}, // TOP
                {5, 1, 3, 7}, // RIGHT
                {1, 0, 2, 3}, // FRONT
                {0, 4, 6, 2}, // LEFT
                {4, 5, 7, 6}, // BACK
                {3, 2, 6, 7}  // BOTTOM
        };

        public Model(float width, float height, float depth, float scaleX, float scaleY, float startX, float startY, boolean isSlim) {
            getPoints().addAll(createPoints(width, height, depth));
            getTexCoords().addAll(createTexCoords(width, height, depth, scaleX, scaleY, startX, startY, isSlim));
            getFaces().addAll(createFaces());
        }

        public static float[] createPoints(float width, float height, float depth) {
            width /= 2F;
            height /= 2F;
            depth /= 2F;

            float[] base = {
                    -width, -height, +depth, // P0
                    +width, -height, +depth, // P1
                    -width, +height, +depth, // P2
                    +width, +height, +depth, // P3
                    -width, -height, -depth, // P4
                    +width, -height, -depth, // P5
                    -width, +height, -depth, // P6
                    +width, +height, -depth  // P7
            };

            float[] points = new float[6 * 8 * 3];
            int p = 0;

            for (int face = 0; face < 6; face++) {
                // Forward 4 vertices
                for (int i = 0; i < 4; i++) {
                    int src = FACE_VERTICES[face][i] * 3;
                    points[p++] = base[src];
                    points[p++] = base[src + 1];
                    points[p++] = base[src + 2];
                }
                // Reverse 4 vertices
                for (int i = 0; i < 4; i++) {
                    int src = FACE_VERTICES[face][i] * 3;
                    points[p++] = base[src];
                    points[p++] = base[src + 1];
                    points[p++] = base[src + 2];
                }
            }
            return points;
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
        
        // Generate triangles per face
        public static int[] createFaces() {
            int[][] faceTriangles = {
                    // TOP
                    {5, 0, 4, 1, 0, 5},
                    {5, 0, 0, 5, 1, 4},
                    // RIGHT
                    {5, 3, 1, 4, 3, 9},
                    {5, 3, 3, 9, 7, 8},
                    // FRONT
                    {1, 4, 0, 5, 2, 10},
                    {1, 4, 2, 10, 3, 9},
                    // LEFT
                    {0, 5, 4, 6, 6, 11},
                    {0, 5, 6, 11, 2, 10},
                    // BACK
                    {4, 6, 5, 7, 7, 12},
                    {4, 6, 7, 12, 6, 11},
                    // BOTTOM
                    {3, 5, 2, 6, 6, 2},
                    {3, 5, 6, 2, 7, 1}
            };

            int[] result = new int[6 * 4 * 3 * 2];
            int f = 0;

            for (int face = 0; face < 6; face++) {
                int baseVertex = face * 8;       // Forward Vertices Index
                int reverseBase = baseVertex + 4; // Reverse Vertices Index

                int[] local = new int[8];
                for (int i = 0; i < 4; i++) {
                    local[FACE_VERTICES[face][i]] = i;
                }

                for (int tri = 0; tri < 2; tri++) {
                    int[] t = faceTriangles[face * 2 + tri];

                    int v0 = baseVertex + local[t[0]];
                    int v1 = baseVertex + local[t[2]];
                    int v2 = baseVertex + local[t[4]];

                    // Forward Triangles
                    result[f++] = v0; result[f++] = t[1];
                    result[f++] = v1; result[f++] = t[3];
                    result[f++] = v2; result[f++] = t[5];

                    // Reverse Triangles
                    int rv0 = reverseBase + local[t[4]];
                    int rv1 = reverseBase + local[t[2]];
                    int rv2 = reverseBase + local[t[0]];

                    result[f++] = rv0; result[f++] = t[5];
                    result[f++] = rv1; result[f++] = t[3];
                    result[f++] = rv2; result[f++] = t[1];
                }
            }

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
