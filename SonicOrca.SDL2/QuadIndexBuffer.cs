using OpenTK.Graphics.OpenGL;
using System;
using System.Collections.Generic;

namespace SonicOrca.SDL2
{
    // OpenGL ES has no GL_QUADS primitive, but every SonicOrca renderer draws
    // quads as sequential vertex groups of four. On Android each quad is
    // therefore drawn as two triangles through a generated index buffer
    // (0,1,2, 0,2,3, 4,5,6, 4,6,7, ...). One index buffer is cached per VAO.
    internal static class QuadIndexBuffer
    {
      private sealed class CacheEntry
      {
        public int BufferId;
        public int CapacityVertices;
      }

      private static readonly Dictionary<int, CacheEntry> Cache = new Dictionary<int, CacheEntry>();

      public static bool IsAndroid => OperatingSystem.IsAndroid();

      // Binds an index buffer covering vertices [0, startVertex+count) to the
      // currently bound VAO and draws the quad range as triangles.
      // startVertex must be a multiple of 4 (all renderer call sites satisfy this).
      public static void DrawQuadsAsTriangles(int vaoId, int startVertex, int count)
      {
        if (count <= 0)
          return;
        if (startVertex % 4 != 0)
        {
          // Degenerate fallback: draw as triangles (geometry will be imperfect,
          // but this path is never hit by the bundled renderers).
          GL.DrawArrays(PrimitiveType.Triangles, startVertex, count);
          return;
        }
        int needed = startVertex + count;
        CacheEntry entry;
        if (!Cache.TryGetValue(vaoId, out entry) || entry.CapacityVertices < needed)
        {
          int capacity = Math.Max(needed, entry?.CapacityVertices ?? 0);
          capacity = (capacity + 3) / 4 * 4;
          if (entry == null)
          {
            entry = new CacheEntry { BufferId = GL.GenBuffer() };
            Cache[vaoId] = entry;
          }
          uint[] indices = new uint[capacity / 4 * 6];
          int p = 0;
          for (uint v = 0; v + 3 < (uint)capacity; v += 4)
          {
            indices[p++] = v;
            indices[p++] = v + 1;
            indices[p++] = v + 2;
            indices[p++] = v;
            indices[p++] = v + 2;
            indices[p++] = v + 3;
          }
          GL.BindBuffer(BufferTarget.ElementArrayBuffer, entry.BufferId);
          GL.BufferData(BufferTarget.ElementArrayBuffer, (IntPtr)(indices.Length * 4), indices, BufferUsageHint.StaticDraw);
          entry.CapacityVertices = capacity;
        }
        else
        {
          GL.BindBuffer(BufferTarget.ElementArrayBuffer, entry.BufferId);
        }
        int indexCount = count / 4 * 6;
        // Byte offset of the first quad of this range inside the index buffer.
        IntPtr offset = (IntPtr)((startVertex / 4 * 6) * 4);
        GL.DrawElements(PrimitiveType.Triangles, indexCount, DrawElementsType.UnsignedInt, offset);
      }
    }
}
