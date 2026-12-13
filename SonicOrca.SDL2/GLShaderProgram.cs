// Decompiled with JetBrains decompiler
// Type: SonicOrca.SDL2.GLShaderProgram
// Assembly: SonicOrca.SDL2, Version=2.0.1012.10520, Culture=neutral, PublicKeyToken=null
// MVID: 8E58CAA6-91C2-4B5A-9120-3E146868C58C
// Assembly location: C:\Games\S2HD_2.0.1012-rc2\SonicOrca.SDL2.dll

using OpenTK.Graphics.OpenGL;
using SonicOrca.Geometry;
using SonicOrca.Graphics;
using System;
using System.Collections.Generic;

namespace SonicOrca.SDL2
{

    internal class GLShaderProgram : IShaderProgram, IDisposable
    {
      private readonly GLGraphicsContext _context;
      private readonly int _glId;
      private readonly Dictionary<string, int> _uniformLocations = new Dictionary<string, int>();
      private readonly float[] _matrixBuffer = new float[16];

      public GLShaderProgram(GLGraphicsContext context, IEnumerable<GLShader> shaders)
      {
        this._context = context;
        this._glId = this.CreateShaderProgram(shaders);
      }

      public virtual void Dispose()
      {
        GL.DeleteProgram(this._glId);
        this._context.ShaderPrograms.Remove((IShaderProgram) this);
      }

      private int CreateShaderProgram(IEnumerable<GLShader> shaders)
      {
        int program = GL.CreateProgram();
        try
        {
          foreach (GLShader shader in shaders)
            GL.AttachShader(program, shader.Id);
          GL.LinkProgram(program);
          int @params;
          GL.GetProgram(program, GetProgramParameterName.LinkStatus, out @params);
          if (@params != 1)
            throw new Exception(GL.GetProgramInfoLog(program));
          this._context.ShaderPrograms.Add((IShaderProgram) this);
        }
        catch
        {
          GL.DeleteProgram(program);
          throw;
        }
        return program;
      }

      public void Activate() => GL.UseProgram(this._glId);

      public int GetAttributeLocation(string name) => GL.GetAttribLocation(this._glId, name);

      public int GetUniformLocation(string name)
      {
        int uniformLocation;
        if (!this._uniformLocations.TryGetValue(name, out uniformLocation))
          uniformLocation = this._uniformLocations[name] = GL.GetUniformLocation(this._glId, name);
        return uniformLocation;
      }

      public void SetUniform(string name, int value)
      {
        int uniformLocation = this.GetUniformLocation(name);
        if (uniformLocation < 0)
          return;
        GL.Uniform1(uniformLocation, value);
      }

      public void SetUniform(string name, float value)
      {
        int uniformLocation = this.GetUniformLocation(name);
        if (uniformLocation < 0)
          return;
        GL.Uniform1(uniformLocation, value);
      }

      public void SetUniform(string name, double value)
      {
        int uniformLocation = this.GetUniformLocation(name);
        if (uniformLocation < 0)
          return;
        GL.Uniform1(uniformLocation, (float) value);
      }

      public void SetUniform(string name, Vector2 value)
      {
        int uniformLocation = this.GetUniformLocation(name);
        if (uniformLocation < 0)
          return;
        GL.Uniform2(uniformLocation, (float) value.X, (float) value.Y);
      }

      public void SetUniform(string name, Vector3 value)
      {
        int uniformLocation = this.GetUniformLocation(name);
        if (uniformLocation < 0)
          return;
        GL.Uniform3(uniformLocation, (float) value.X, (float) value.Y, (float) value.Z);
      }

      public void SetUniform(string name, Vector4 value)
      {
        int uniformLocation = this.GetUniformLocation(name);
        if (uniformLocation < 0)
          return;
        GL.Uniform4(uniformLocation, (float) value.X, (float) value.Y, (float) value.Z, (float) value.W);
      }

      public void SetUniform(string name, Matrix4 value)
      {
        int uniformLocation = this.GetUniformLocation(name);
        if (uniformLocation < 0)
          return;
        float[] matrixBuffer = this._matrixBuffer;
        matrixBuffer[0] = (float) value.M11;
        matrixBuffer[1] = (float) value.M21;
        matrixBuffer[2] = (float) value.M31;
        matrixBuffer[3] = (float) value.M41;
        matrixBuffer[4] = (float) value.M12;
        matrixBuffer[5] = (float) value.M22;
        matrixBuffer[6] = (float) value.M32;
        matrixBuffer[7] = (float) value.M42;
        matrixBuffer[8] = (float) value.M13;
        matrixBuffer[9] = (float) value.M23;
        matrixBuffer[10] = (float) value.M33;
        matrixBuffer[11] = (float) value.M43;
        matrixBuffer[12] = (float) value.M14;
        matrixBuffer[13] = (float) value.M24;
        matrixBuffer[14] = (float) value.M34;
        matrixBuffer[15] = (float) value.M44;
        GL.UniformMatrix4(uniformLocation, 1, false, matrixBuffer);
      }

      public void SetUniform(string name, Colour value)
      {
        int uniformLocation = this.GetUniformLocation(name);
        if (uniformLocation < 0)
          return;
        GL.Uniform4(uniformLocation, (float) value.Red / (float) byte.MaxValue, (float) value.Green / (float) byte.MaxValue, (float) value.Blue / (float) byte.MaxValue, (float) value.Alpha / (float) byte.MaxValue);
      }
    }
}
