// Decompiled with JetBrains decompiler
// Type: SonicOrca.SDL2.GLTexture
// Assembly: SonicOrca.SDL2, Version=2.0.1012.10520, Culture=neutral, PublicKeyToken=null
// MVID: 8E58CAA6-91C2-4B5A-9120-3E146868C58C
// Assembly location: C:\Games\S2HD_2.0.1012-rc2\SonicOrca.SDL2.dll

using OpenTK.Graphics.OpenGL;
using SonicOrca.Graphics;
using SonicOrca.Resources;
using System;

namespace SonicOrca.SDL2
{

    internal class GLTexture : ITexture, IDisposable, ILoadedResource
    {
      private readonly GLGraphicsContext _context;
      private int _glId;
      private TextureFiltering _filtering;
      private TextureWrapping _wrapping;

      public Resource Resource { get; set; }

      public int Width { get; private set; }

      public int Height { get; private set; }

      public TextureFiltering Filtering
      {
        get => this._filtering;
        set
        {
          if (value == this._filtering)
            return;
          TextureMinFilter textureMinFilter = TextureMinFilter.Linear;
          TextureMagFilter textureMagFilter = TextureMagFilter.Linear;
          if ((this._filtering = value) == TextureFiltering.NearestNeighbour)
          {
            textureMinFilter = TextureMinFilter.Nearest;
            textureMagFilter = TextureMagFilter.Nearest;
          }
          GL.BindTexture(TextureTarget.Texture2D, this._glId);
          GL.TexParameter(TextureTarget.Texture2D, TextureParameterName.TextureMinFilter, (int) textureMinFilter);
          GL.TexParameter(TextureTarget.Texture2D, TextureParameterName.TextureMagFilter, (int) textureMagFilter);
        }
      }

      public TextureWrapping Wrapping
      {
        get => this._wrapping;
        set
        {
          if (value == this._wrapping)
            return;
          this._wrapping = value;
          TextureWrapMode textureWrapMode;
          switch (value)
          {
            case TextureWrapping.Clamp:
              textureWrapMode = TextureWrapMode.Clamp;
              break;
            case TextureWrapping.RepeatMirrored:
              textureWrapMode = TextureWrapMode.MirroredRepeat;
              break;
            default:
              textureWrapMode = TextureWrapMode.Repeat;
              break;
          }
          GL.BindTexture(TextureTarget.Texture2D, this._glId);
          GL.TexParameter(TextureTarget.Texture2D, TextureParameterName.TextureWrapS, (int) textureWrapMode);
          GL.TexParameter(TextureTarget.Texture2D, TextureParameterName.TextureWrapT, (int) textureWrapMode);
        }
      }

      public int Id => this._glId;

      public GLTexture(
        GLGraphicsContext context,
        int width,
        int height,
        int channels,
        byte[] argb,
        bool toCompress = false)
      {
        this._context = context;
        this.Width = width;
        this.Height = height;
        this._glId = GL.GenTexture();
        GL.BindTexture(TextureTarget.Texture2D, this._glId);
        // Rows of tightly packed pixels need byte alignment; the GL default of
        // 4 would corrupt odd-width RGB images.
        GL.PixelStore(PixelStoreParameter.UnpackAlignment, 1);
        // S3TC/DXT compression is not available on most Android GPUs (ETC2/ASTC
        // are the norms there); upload uncompressed on Android.
        if (toCompress && !OperatingSystem.IsAndroid())
          GL.TexImage2D<byte>(TextureTarget.Texture2D, 0, PixelInternalFormat.CompressedRgbaS3tcDxt1Ext, width, height, 0, channels == 3 ? PixelFormat.Rgb : PixelFormat.Rgba, PixelType.UnsignedByte, argb);
        else
          // Some GLES drivers sample a 3-channel RGB texture as black when it
          // is uploaded into an RGBA internal format. Expanding to RGBA on the
          // CPU is cheap (only the few source textures without alpha) and
          // avoids that driver dependency entirely.
          GL.TexImage2D<byte>(TextureTarget.Texture2D, 0, PixelInternalFormat.Rgba, width, height, 0, PixelFormat.Rgba, PixelType.UnsignedByte, ToRgba(width, height, channels, argb));
        this._filtering = TextureFiltering.Linear;
        GL.TexParameter(TextureTarget.Texture2D, TextureParameterName.TextureMinFilter, 9729);
        GL.TexParameter(TextureTarget.Texture2D, TextureParameterName.TextureMagFilter, 9729);
        this._wrapping = TextureWrapping.Clamp;
        GL.TexParameter(TextureTarget.Texture2D, TextureParameterName.TextureWrapS, 10496);
        GL.TexParameter(TextureTarget.Texture2D, TextureParameterName.TextureWrapT, 10496);
        this._context.Textures.Add((ITexture) this);
      }

      /// <summary>
      /// Expand tightly packed RGB pixels to RGBA (opaque alpha). Other channel
      /// counts are passed through unchanged.
      /// </summary>
      private static byte[] ToRgba(int width, int height, int channels, byte[] data)
      {
        if (channels != 3 || data == null)
          return data;
        int pixels = width * height;
        byte[] rgba = new byte[pixels * 4];
        for (int i = 0, j = 0; i < pixels; ++i, j += 3)
        {
          rgba[i * 4] = data[j];
          rgba[i * 4 + 1] = data[j + 1];
          rgba[i * 4 + 2] = data[j + 2];
          rgba[i * 4 + 3] = byte.MaxValue;
        }
        return rgba;
      }

      public void Dispose()
      {
        GL.DeleteTexture(this._glId);
        this._context.Textures.Remove((ITexture) this);
      }

      public void OnLoaded()
      {
      }

      public byte[] GetArgbData()
      {
        byte[] pixels = new byte[this.Width * this.Height * 4];
        // glGetTexImage was removed in OpenGL ES; texture read-back is only
        // used by desktop debug/export paths. Return a blank buffer on Android
        // instead of calling a missing entry point.
        if (OperatingSystem.IsAndroid())
          return pixels;
        GL.GetTexImage<byte>(TextureTarget.Texture2D, 0, PixelFormat.Rgba, PixelType.UnsignedByte, pixels);
        int num1 = this.Width * 4;
        for (int index1 = 0; index1 < this.Height / 2; ++index1)
        {
          for (int index2 = 0; index2 < this.Width; ++index2)
          {
            int index3 = index1 * num1 + index2 * 4;
            int index4 = (this.Height - index1 - 1) * num1 + index2 * 4;
            byte num2 = pixels[index3];
            byte num3 = pixels[index3 + 1];
            byte num4 = pixels[index3 + 2];
            byte num5 = pixels[index3 + 3];
            pixels[index3] = pixels[index4];
            pixels[index3 + 1] = pixels[index4 + 1];
            pixels[index3 + 2] = pixels[index4 + 2];
            pixels[index3 + 3] = pixels[index4 + 3];
            pixels[index4] = num2;
            pixels[index4 + 1] = num3;
            pixels[index4 + 2] = num4;
            pixels[index4 + 3] = num5;
          }
        }
        for (int index = 0; index < pixels.Length; index += 4)
        {
          byte num6 = pixels[index];
          byte num7 = pixels[index + 1];
          byte num8 = pixels[index + 2];
          byte num9 = pixels[index + 3];
          pixels[index] = num8;
          pixels[index + 1] = num7;
          pixels[index + 2] = num6;
          pixels[index + 3] = num9;
        }
        return pixels;
      }

      public void SetArgbData(int width, int height, byte[] data)
      {
        PixelFormat format = PixelFormat.Bgra;
        if (data.Length < width * height * 4)
          format = PixelFormat.Bgr;
        GL.BindTexture(TextureTarget.Texture2D, this._glId);
        if (OperatingSystem.IsAndroid())
        {
          // BGRA upload format is an optional ES extension; swap to RGBA on the CPU for compatibility.
          int channels = format == PixelFormat.Bgr ? 3 : 4;
          byte[] rgba = new byte[data.Length];
          for (int i = 0; i + channels - 1 < data.Length; i += channels)
          {
            rgba[i] = data[i + 2];
            rgba[i + 1] = data[i + 1];
            rgba[i + 2] = data[i];
            if (channels == 4)
              rgba[i + 3] = data[i + 3];
          }
          GL.TexImage2D<byte>(TextureTarget.Texture2D, 0, PixelInternalFormat.Rgba, width, height, 0, channels == 3 ? PixelFormat.Rgb : PixelFormat.Rgba, PixelType.UnsignedByte, rgba);
          return;
        }
        GL.TexImage2D<byte>(TextureTarget.Texture2D, 0, PixelInternalFormat.Rgba, width, height, 0, format, PixelType.UnsignedByte, data);
      }
    }
}
