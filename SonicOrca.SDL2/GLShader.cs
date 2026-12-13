// Decompiled with JetBrains decompiler
// Type: SonicOrca.SDL2.GLShader
// Assembly: SonicOrca.SDL2, Version=2.0.1012.10520, Culture=neutral, PublicKeyToken=null
// MVID: 8E58CAA6-91C2-4B5A-9120-3E146868C58C
// Assembly location: C:\Games\S2HD_2.0.1012-rc2\SonicOrca.SDL2.dll

using OpenTK.Graphics.OpenGL;
using SonicOrca.Graphics;
using System;
using System.Collections.Generic;
using System.IO;
using System.Text;
using System.Text.RegularExpressions;

namespace SonicOrca.SDL2
{

    internal class GLShader : IShader, IDisposable
    {
      private static readonly IReadOnlyList<OpenTK.Graphics.OpenGL.ShaderType> ShaderTypeConversionTable = (IReadOnlyList<OpenTK.Graphics.OpenGL.ShaderType>) new OpenTK.Graphics.OpenGL.ShaderType[6]
      {
        OpenTK.Graphics.OpenGL.ShaderType.FragmentShader,
        OpenTK.Graphics.OpenGL.ShaderType.VertexShader,
        OpenTK.Graphics.OpenGL.ShaderType.GeometryShader,
        OpenTK.Graphics.OpenGL.ShaderType.GeometryShader,
        OpenTK.Graphics.OpenGL.ShaderType.TessEvaluationShader,
        OpenTK.Graphics.OpenGL.ShaderType.TessControlShader
      };
      private readonly OpenTK.Graphics.OpenGL.ShaderType _type;
      private readonly string _sourceCode;
      private int _glId;

      // Desktop GLSL 330 allows implicit int -> float conversions that ES
      // 3.00 drivers (Mali, ANGLE) reject, e.g. "float lightness = 0;" or
      // "vec4(colour.rgb, 0)". Rewriting the integer literals to floats is
      // value-preserving. android/tools/normalise_shaders.py does the full
      // job at import/build time; this is the runtime safety net for shaders
      // already copied into the app files directory by an older version.
      private static readonly Regex FloatInitializer =
        new Regex(@"\bfloat\s+(\w+)\s*=\s*(-?\d+)\s*;", RegexOptions.Compiled);
      private static readonly Regex FloatConstructor =
        new Regex(@"\b(vec[234]|mat[234])\s*\(([^()]*)\)", RegexOptions.Compiled);
      private static readonly Regex IntegerLiteral =
        new Regex(@"(?<![\w.])(-?\d+)(?![\w.])", RegexOptions.Compiled);

      private static string NormaliseIntegerLiterals(string source)
      {
        source = FloatInitializer.Replace(source,
          m => $"float {m.Groups[1].Value} = {m.Groups[2].Value}.0;");
        for (int pass = 0; pass < 8; pass++)
        {
          bool changed = false;
          source = FloatConstructor.Replace(source, m =>
          {
            string args = IntegerLiteral.Replace(m.Groups[2].Value, n =>
            {
              changed = true;
              return n.Groups[1].Value + ".0";
            });
            return m.Groups[1].Value + "(" + args + ")";
          });
          if (!changed)
            break;
        }
        return source;
      }

      public int Id => this._glId;

      // Converts desktop GLSL (330 / compatibility style used by the original
      // shader files) to GLSL ES 3.00 for Android. Only applied on Android;
      // desktop builds keep the original source untouched.
      private static string ToGlesShaderSource(SonicOrca.Graphics.ShaderType type, string source)
      {
        if (!OperatingSystem.IsAndroid())
          return source;
        bool isFragment = type == SonicOrca.Graphics.ShaderType.Fragment;
        string src = source;
        // Strip any existing "#version ..." line (or the whole leading version block).
        src = System.Text.RegularExpressions.Regex.Replace(src, @"^\s*#version[^\n]*(?:\n|$)", string.Empty, System.Text.RegularExpressions.RegexOptions.Multiline);
        StringBuilder header = new StringBuilder();
        header.AppendLine("#version 300 es");
        if (isFragment)
        {
          header.AppendLine("precision highp float;");
          header.AppendLine("precision highp int;");
        }
        else
        {
          header.AppendLine("precision highp float;");
          header.AppendLine("precision highp int;");
        }
        if (isFragment)
        {
          src = System.Text.RegularExpressions.Regex.Replace(src, @"\bvarying\b", "in");
          src = System.Text.RegularExpressions.Regex.Replace(src, @"\btexture2D\b", "texture");
          src = System.Text.RegularExpressions.Regex.Replace(src, @"\btextureCube\b", "texture");
          if (src.Contains("gl_FragColor"))
          {
            src = System.Text.RegularExpressions.Regex.Replace(src, @"\bgl_FragColor\b", "pc_fragColor");
            header.AppendLine("layout(location = 0) out vec4 pc_fragColor;");
          }
        }
        else
        {
          src = System.Text.RegularExpressions.Regex.Replace(src, @"\battribute\b", "in");
          src = System.Text.RegularExpressions.Regex.Replace(src, @"\bvarying\b", "out");
        }
        src = GLShader.NormaliseIntegerLiterals(src);
        return header.ToString() + src;
      }

      public GLShader(SonicOrca.Graphics.ShaderType type, string sourceCode)
      {
        this._type = GLShader.ShaderTypeConversionTable[(int) type];
        this._sourceCode = GLShader.ToGlesShaderSource(type, sourceCode);
        this._glId = GL.CreateShader(this._type);
        try
        {
          GL.ShaderSource(this._glId, this._sourceCode);
          GL.CompileShader(this._glId);
          int @params;
          GL.GetShader(this._glId, ShaderParameter.CompileStatus, out @params);
          if (@params != 1)
          {
            string shaderInfoLog = GL.GetShaderInfoLog(this._glId);
            throw new SDL2Exception($"Error compiling shader.\n\n{shaderInfoLog}", (Exception) new InvalidDataException(shaderInfoLog));
          }
        }
        catch
        {
          GL.DeleteShader(this._glId);
          throw;
        }
      }

      public void Dispose() => GL.DeleteShader(this._glId);
    }
}
