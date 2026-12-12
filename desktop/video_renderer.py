"""Application-owned OpenGL YUV renderer; no external player or RGB conversion."""
from array import array

from PySide6.QtGui import QOpenGLContext, QSurfaceFormat, QVector2D, QVector3D
from PySide6.QtOpenGL import (QOpenGLBuffer, QOpenGLPixelTransferOptions, QOpenGLShader,
                             QOpenGLShaderProgram, QOpenGLTexture, QOpenGLVertexArrayObject)


def configure_graphics():
    surface = QSurfaceFormat()
    surface.setVersion(3, 3)
    surface.setProfile(QSurfaceFormat.OpenGLContextProfile.CoreProfile)
    surface.setSwapInterval(0)
    surface.setDepthBufferSize(0)
    surface.setStencilBufferSize(0)
    QSurfaceFormat.setDefaultFormat(surface)


VERTEX = '''#version 330
layout(location=0) in vec2 position;
layout(location=1) in vec2 texturePosition;
out vec2 uv;
void main() { gl_Position=vec4(position,0.0,1.0); uv=texturePosition; }
'''
FRAGMENT = '''#version 330
in vec2 uv;
out vec4 pixel;
uniform sampler2D planeY;
uniform sampler2D planeU;
uniform sampler2D planeV;
uniform vec2 scaleY;
uniform vec2 scaleU;
uniform vec2 scaleV;
uniform float yOffset;
uniform float yScale;
uniform vec3 red;
uniform vec3 green;
uniform vec3 blue;
void main() {
  float y=(texture(planeY,uv*scaleY).r-yOffset)*yScale;
  float u=texture(planeU,uv*scaleU).r-128.0/255.0;
  float v=texture(planeV,uv*scaleV).r-128.0/255.0;
  vec3 yuv=vec3(y,u,v);
  pixel=vec4(dot(red,yuv),dot(green,yuv),dot(blue,yuv),1.0);
}
'''


class YuvRenderer:
    def __init__(self):
        self.program = QOpenGLShaderProgram()
        for kind, source in ((QOpenGLShader.ShaderTypeBit.Vertex, VERTEX),
                             (QOpenGLShader.ShaderTypeBit.Fragment, FRAGMENT)):
            if not self.program.addShaderFromSourceCode(kind, source):
                raise RuntimeError(self.program.log())
        if not self.program.link():
            raise RuntimeError(self.program.log())
        names = ('planeY', 'planeU', 'planeV', 'scaleY', 'scaleU', 'scaleV', 'yOffset', 'yScale', 'red', 'green', 'blue')
        self.locations = {name: self.program.uniformLocation(name.encode('ascii')) for name in names}
        self.vao = QOpenGLVertexArrayObject()
        self.vao.create()
        self.vao.bind()
        self.vbo = QOpenGLBuffer(QOpenGLBuffer.Type.VertexBuffer)
        self.vbo.create()
        self.vbo.bind()
        vertices = array('f', [-1, 1, 0, 0, -1, -1, 0, 1, 1, 1, 1, 0, 1, -1, 1, 1]).tobytes()
        self.vbo.allocate(vertices, len(vertices))
        self.program.bind()
        for location, offset in ((0, 0), (1, 8)):
            self.program.enableAttributeArray(location)
            self.program.setAttributeBuffer(location, 0x1406, offset, 2, 16)
        self.program.release()
        self.vbo.release()
        self.vao.release()
        self.textures = []
        self.sizes = None
        self.uploaded_frame = None
        context = QOpenGLContext.currentContext()
        gpu = context.functions().glGetString(0x1F01)
        if isinstance(gpu, bytes):
            gpu = gpu.decode('utf-8', errors='replace')
        self.description = f'OpenGL {context.format().majorVersion()}.{context.format().minorVersion()} · {gpu} · YUV shader'

    def upload(self, frame):
        if frame is self.uploaded_frame:
            return
        sizes = tuple((plane.line_size, plane.height) for plane in frame.planes)
        if len(sizes) != 3:
            raise ValueError('GPU renderer requires planar YUV420')
        if sizes != self.sizes:
            for texture in self.textures:
                texture.destroy()
            self.textures = []
            for width, height in sizes:
                texture = QOpenGLTexture(QOpenGLTexture.Target.Target2D)
                texture.setFormat(QOpenGLTexture.TextureFormat.R8_UNorm)
                texture.setSize(width, height)
                texture.setMipLevels(1)
                texture.allocateStorage(QOpenGLTexture.PixelFormat.Red, QOpenGLTexture.PixelType.UInt8)
                texture.setMinMagFilters(QOpenGLTexture.Filter.Linear, QOpenGLTexture.Filter.Linear)
                texture.setWrapMode(QOpenGLTexture.WrapMode.ClampToEdge)
                self.textures.append(texture)
            self.sizes = sizes
        options = QOpenGLPixelTransferOptions()
        options.setAlignment(1)
        for texture, plane in zip(self.textures, frame.planes):
            texture.setData(QOpenGLTexture.PixelFormat.Red, QOpenGLTexture.PixelType.UInt8, memoryview(plane), options)
        self.uploaded_frame = frame

    def draw(self, frame, rect, widget_height, ratio):
        self.upload(frame)
        gl = QOpenGLContext.currentContext().functions()
        gl.glViewport(round(rect.x() * ratio), round((widget_height - rect.bottom()) * ratio),
                      round(rect.width() * ratio), round(rect.height() * ratio))
        gl.glDisable(0x0B71)
        gl.glDisable(0x0BE2)
        self.program.bind()
        self.vao.bind()
        for index, (name, texture, plane) in enumerate(zip(('Y', 'U', 'V'), self.textures, frame.planes)):
            texture.bind(index)
            self.program.setUniformValue(self.locations['plane' + name], index)
            self.program.setUniformValue(self.locations['scale' + name], QVector2D(plane.width / plane.line_size, 1))
        full = int(frame.color_range) == 2
        bt709 = int(frame.colorspace) == 1
        # Use the typed GL call: PySide's scalar int/float overload selection can
        # choose glUniform1i for a float uniform and silently leave it at zero.
        gl.glUniform1f(self.locations['yOffset'], 0.0 if full else 16 / 255)
        gl.glUniform1f(self.locations['yScale'], 1.0 if full else 255 / 219)
        if bt709:
            coefficients = ((1, 0, 1.5748 if full else 1.7927),
                            (1, -0.1873 if full else -0.2132, -0.4681 if full else -0.5329),
                            (1, 1.8556 if full else 2.1124, 0))
        else:
            coefficients = ((1, 0, 1.402 if full else 1.596),
                            (1, -0.3441 if full else -0.3918, -0.7141 if full else -0.813),
                            (1, 1.772 if full else 2.0172, 0))
        for name, row in zip(('red', 'green', 'blue'), coefficients):
            self.program.setUniformValue(self.locations[name], QVector3D(*row))
        gl.glDrawArrays(0x0005, 0, 4)
        for index, texture in enumerate(self.textures):
            texture.release(index)
        self.vao.release()
        self.program.release()

    def destroy(self):
        for texture in self.textures:
            texture.destroy()
        self.textures = []
        self.vbo.destroy()
        self.vao.destroy()
        self.program.removeAllShaders()
        self.uploaded_frame = None
