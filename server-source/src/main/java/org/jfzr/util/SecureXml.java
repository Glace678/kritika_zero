/* 【模块职责】提供统一的受限常规文件读取、路径根归属校验与安全 XML 工厂构建基座。
 * 【上游入口与下游输出】CombatXml、StageXml、StageNode、SdbEconomyXml、RegisteredProjectileCatalog 与 SdbImportLimits 复用。
 * 【线程模型与不变量】无状态纯工具类；拒绝符号链接与非常规文件，元数据与流式读取双阶段强制体积与深度上限。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更默认上限或安全属性后同步运行 SecureXmlLoadersTest 与既有回归测试。
 */

package org.jfzr.util;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import org.xml.sax.SAXException;

public final class SecureXml {
  public static final long DEFAULT_MAX_FILE_BYTES = 64L * 1024L * 1024L;
  public static final int DEFAULT_MAX_ELEMENT_DEPTH = 64;

  private static final int READ_BUFFER_SIZE = 64 * 1024;
  private static final String DISALLOW_DOCTYPE_DECL =
      "http://apache.org/xml/features/disallow-doctype-decl";
  private static final String MAX_ELEMENT_DEPTH_PROPERTY =
      "http://www.oracle.com/xml/jaxp/properties/maxElementDepth";
  private static final String JDK_MAX_ELEMENT_DEPTH = "jdk.xml.maxElementDepth";
  private static final String JDK_ENTITY_EXPANSION_LIMIT = "jdk.xml.entityExpansionLimit";
  private static final String JDK_TOTAL_ENTITY_SIZE_LIMIT = "jdk.xml.totalEntitySizeLimit";

  private SecureXml() {}

  public static Path resolveRegularFileUnderRoot(Path root, String relativePath)
      throws IOException {
    if (root == null || relativePath == null || relativePath.isEmpty()) {
      throw new IOException("Root directory and relative path must be non-empty");
    }
    Path realRoot = root.toRealPath();
    Path candidate = realRoot.resolve(relativePath).normalize();
    if (!candidate.startsWith(realRoot) || candidate.equals(realRoot)) {
      throw new IOException("XML path escapes root directory: " + relativePath);
    }
    rejectSymbolicLinkComponents(realRoot, candidate);
    BasicFileAttributes attrs =
        Files.readAttributes(candidate, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (!attrs.isRegularFile()) {
      throw new IOException("Refusing non-regular file: " + candidate.getFileName());
    }
    if (!candidate.toRealPath().startsWith(realRoot)) {
      throw new IOException("XML real path escapes root directory: " + relativePath);
    }
    return candidate;
  }

  private static void rejectSymbolicLinkComponents(Path realRoot, Path candidate)
      throws IOException {
    Path cursor = realRoot;
    for (Path part : realRoot.relativize(candidate)) {
      cursor = cursor.resolve(part);
      if (Files.isSymbolicLink(cursor)) {
        throw new IOException("Refusing symbolic link: " + candidate.getFileName());
      }
    }
  }

  public static byte[] readRegularFileBytes(Path path) throws IOException {
    return readRegularFileBytes(path, DEFAULT_MAX_FILE_BYTES);
  }

  public static byte[] readRegularFileBytes(Path path, long maxBytes) throws IOException {
    BasicFileAttributes attrs = requireRegularFileWithinLimit(path, maxBytes);
    try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
      int initialCapacity = (int) Math.min(Math.max(attrs.size(), 256L), READ_BUFFER_SIZE);
      var output = new ByteArrayOutputStream(initialCapacity);
      byte[] buffer = new byte[READ_BUFFER_SIZE];
      long total = 0L;
      int read;
      while ((read = input.read(buffer)) != -1) {
        total += read;
        if (total > maxBytes) {
          throw new IllegalArgumentException(
              "XML file stream exceeds size limit: "
                  + path.getFileName()
                  + " (>"
                  + maxBytes
                  + " bytes)");
        }
        output.write(buffer, 0, read);
      }
      return output.toByteArray();
    }
  }

  public static InputStream openBoundedRegularFileStream(Path path, long maxBytes)
      throws IOException {
    requireRegularFileWithinLimit(path, maxBytes);
    InputStream raw = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
    return boundedInputStream(raw, maxBytes);
  }

  public static InputStream boundedInputStream(InputStream source, long maxBytes) {
    if (source == null) {
      throw new IllegalArgumentException("XML input stream must not be null");
    }
    requirePositiveBytes(maxBytes);
    return new BoundedInputStream(source, maxBytes);
  }

  private static BasicFileAttributes requireRegularFileWithinLimit(Path path, long maxBytes)
      throws IOException {
    if (path == null) {
      throw new IllegalArgumentException("XML file path must not be null");
    }
    requirePositiveBytes(maxBytes);
    BasicFileAttributes attrs =
        Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (attrs.isSymbolicLink()) {
      throw new IOException("Refusing symbolic link: " + path.getFileName());
    }
    if (!attrs.isRegularFile()) {
      throw new IOException("Refusing non-regular file: " + path.getFileName());
    }
    if (attrs.size() > maxBytes) {
      throw new IllegalArgumentException(
          "XML file exceeds size limit: "
              + path.getFileName()
              + " ("
              + attrs.size()
              + " > "
              + maxBytes
              + " bytes)");
    }
    return attrs;
  }

  private static void requirePositiveBytes(long maxBytes) {
    if (maxBytes <= 0L) {
      throw new IllegalArgumentException("XML max bytes must be positive: " + maxBytes);
    }
  }

  private static void requirePositiveDepth(int maxElementDepth) {
    if (maxElementDepth <= 0) {
      throw new IllegalArgumentException(
          "XML max element depth must be positive: " + maxElementDepth);
    }
  }

  public static DocumentBuilderFactory newDocumentBuilderFactory()
      throws ParserConfigurationException {
    return newDocumentBuilderFactory(DEFAULT_MAX_ELEMENT_DEPTH);
  }

  public static DocumentBuilderFactory newDocumentBuilderFactory(int maxElementDepth)
      throws ParserConfigurationException {
    requirePositiveDepth(maxElementDepth);
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature(DISALLOW_DOCTYPE_DECL, true);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    factory.setAttribute(MAX_ELEMENT_DEPTH_PROPERTY, String.valueOf(maxElementDepth));
    factory.setXIncludeAware(false);
    factory.setExpandEntityReferences(false);
    return factory;
  }

  public static SAXParser newSaxParser() throws ParserConfigurationException, SAXException {
    return newSaxParser(DEFAULT_MAX_ELEMENT_DEPTH);
  }

  public static SAXParser newSaxParser(int maxElementDepth)
      throws ParserConfigurationException, SAXException {
    requirePositiveDepth(maxElementDepth);
    SAXParserFactory factory = SAXParserFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature(DISALLOW_DOCTYPE_DECL, true);
    factory.setXIncludeAware(false);
    SAXParser parser = factory.newSAXParser();
    parser.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    parser.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    parser.setProperty(MAX_ELEMENT_DEPTH_PROPERTY, String.valueOf(maxElementDepth));
    return parser;
  }

  public static XMLInputFactory newXmlInputFactory(int maxElementDepth) {
    requirePositiveDepth(maxElementDepth);
    XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
    setIfSupported(factory, XMLConstants.FEATURE_SECURE_PROCESSING, Boolean.TRUE);
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE);
    factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    setIfSupported(factory, JDK_MAX_ELEMENT_DEPTH, maxElementDepth);
    setIfSupported(factory, JDK_ENTITY_EXPANSION_LIMIT, 1);
    setIfSupported(factory, JDK_TOTAL_ENTITY_SIZE_LIMIT, 1024);
    factory.setXMLResolver(
        (publicId, systemId, baseUri, namespace) -> {
          throw new XMLStreamException("External XML references are forbidden");
        });
    return factory;
  }

  private static void setIfSupported(XMLInputFactory factory, String property, Object value) {
    if (factory.isPropertySupported(property)) {
      factory.setProperty(property, value);
    }
  }

  private static final class BoundedInputStream extends FilterInputStream {
    private final long maxBytes;
    private long totalRead;

    private BoundedInputStream(InputStream in, long maxBytes) {
      super(in);
      this.maxBytes = maxBytes;
    }

    @Override
    public int read() throws IOException {
      int value = super.read();
      if (value != -1) {
        account(1L);
      }
      return value;
    }

    @Override
    public int read(byte[] buffer, int off, int len) throws IOException {
      if (len <= 0) {
        return super.read(buffer, off, len);
      }
      long remainingPlusOne = Math.max(1L, (maxBytes - totalRead) + 1L);
      int boundedLen = (int) Math.min(len, remainingPlusOne);
      int count = super.read(buffer, off, boundedLen);
      if (count > 0) {
        account(count);
      }
      return count;
    }

    @Override
    public long skip(long n) throws IOException {
      if (n <= 0L) {
        return 0L;
      }
      long remainingPlusOne = Math.max(1L, (maxBytes - totalRead) + 1L);
      long skipped = super.skip(Math.min(n, remainingPlusOne));
      if (skipped > 0L) {
        account(skipped);
      }
      return skipped;
    }

    private void account(long bytes) {
      totalRead += bytes;
      if (totalRead > maxBytes) {
        throw new IllegalArgumentException(
            "XML input stream exceeds size limit (>" + maxBytes + " bytes)");
      }
    }
  }
}
