package com.cloudscape.common;

/**
 * Receives quads in region-local block coordinates. Kept as a plain interface
 * so the mesher never touches loader or Minecraft classes.
 */
public interface QuadSink {
    void quad(float x1, float y1, float z1,
              float x2, float y2, float z2,
              float x3, float y3, float z3,
              float x4, float y4, float z4,
              float shade);
}
