/* Local build shim: map ES1 header needs onto ES2 (NDK GLES/gl.h substitute). */
#ifndef LOCAL_GLES_GL_SHIM_H
#define LOCAL_GLES_GL_SHIM_H
#include <stdint.h>
#include <GLES2/gl2.h>
#include <KHR/khrplatform.h>
typedef int32_t GLfixed;
#ifndef GLfixed_defined
#define GLfixed_defined 1
#endif
/* enums used by SDL ES1 renderer (values from OES extensions = ES2 core) */
#define GL_FRAMEBUFFER_OES              0x8D40
#define GL_RENDERBUFFER_OES             0x8D41
#define GL_FRAMEBUFFER_BINDING_OES      0x8CA6
#define GL_COLOR_ATTACHMENT0_OES        0x8CE0
#define GL_FRAMEBUFFER_COMPLETE_OES     0x8CD5
#define GL_FUNC_ADD_OES                 0x8006
#define GL_FUNC_SUBTRACT_OES            0x800A
#define GL_FUNC_REVERSE_SUBTRACT_OES    0x800B
#define GL_BLEND_EQUATION_OES           0x8009
#define GL_BLEND_EQUATION_RGB_OES       0x8009
#define GL_BLEND_EQUATION_ALPHA_OES     0x883D
#define GL_MIN_OES                      0x8007
#define GL_MAX_OES                      0x8008
/* OES entry points -> ES2 core entry points (same signatures) */
#define glBlendEquationOES          glBlendEquation
#define glBlendEquationSeparateOES  glBlendEquationSeparate
#define glBlendFuncSeparateOES      glBlendFuncSeparate
#define glGenFramebuffersOES        glGenFramebuffers
#define glBindFramebufferOES        glBindFramebuffer
#define glFramebufferTexture2DOES   glFramebufferTexture2D
#define glCheckFramebufferStatusOES glCheckFramebufferStatus
#define glDeleteFramebuffersOES     glDeleteFramebuffers
#define glGenRenderbuffersOES       glGenRenderbuffers
#define glBindRenderbufferOES       glBindRenderbuffer
#define glRenderbufferStorageOES    glRenderbufferStorage
#define glDeleteRenderbuffersOES    glDeleteRenderbuffers
#define glFramebufferRenderbufferOES glFramebufferRenderbuffer
#define glGetRenderbufferParameterivOES glGetRenderbufferParameteriv
#define GL_MODELVIEW                    0x1700
#define GL_PROJECTION                   0x1701
#define GL_TEXTURE                      0x1702
#define GL_STACK_OVERFLOW               0x0503
#define GL_STACK_UNDERFLOW              0x0504
#define GL_VERTEX_ARRAY                 0x8074
#define GL_NORMAL_ARRAY                 0x8075
#define GL_COLOR_ARRAY                  0x8076
#define GL_TEXTURE_COORD_ARRAY          0x8078
/* ES1 fixed-pipeline entry points provided by libGLESv1_CM */
#ifdef __cplusplus
extern "C" {
#endif
void glColor4f(GLfloat r, GLfloat g, GLfloat b, GLfloat a);
void glColorPointer(GLint size, GLenum type, GLsizei stride, const void *pointer);
void glEnableClientState(GLenum array);
void glDisableClientState(GLenum array);
void glLoadIdentity(void);
void glMatrixMode(GLenum mode);
void glOrthof(GLfloat left, GLfloat right, GLfloat bottom, GLfloat top, GLfloat zNear, GLfloat zFar);
void glTexCoordPointer(GLint size, GLenum type, GLsizei stride, const void *pointer);
void glVertexPointer(GLint size, GLenum type, GLsizei stride, const void *pointer);
void glDrawTexiOES(GLint x, GLint y, GLint z, GLint width, GLint height);
void glDrawTexfOES(GLfloat x, GLfloat y, GLfloat z, GLfloat width, GLfloat height);
void glTexEnvf(GLenum target, GLenum pname, GLfloat param);
#ifdef __cplusplus
}
#endif
#endif
