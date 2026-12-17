// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.objectweb.asm.ClassReader;

/** Reads SafeRE's own compiled class files, for tests that check bytecode shape. */
final class ClassFileFacts {

  private ClassFileFacts() {}

  /**
   * Returns readers for every class file of package {@code org.safere}, from a directory or jar.
   */
  static List<ClassReader> allClasses() {
    try {
      Path location =
          Path.of(Pattern.class.getProtectionDomain().getCodeSource().getLocation().toURI());
      if (Files.isDirectory(location)) {
        return readClasses(location.resolve("org/safere"));
      }
      try (FileSystem jar = FileSystems.newFileSystem(location)) {
        return readClasses(jar.getPath("org/safere"));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Returns a reader for one class of package {@code org.safere}, by its simple binary name. */
  static ClassReader read(String simpleBinaryName) {
    try (InputStream in = Pattern.class.getResourceAsStream(simpleBinaryName + ".class")) {
      if (in == null) {
        throw new IllegalArgumentException("No class file for " + simpleBinaryName);
      }
      return new ClassReader(in);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static List<ClassReader> readClasses(Path packageDirectory) throws IOException {
    List<Path> classFiles;
    try (Stream<Path> files = Files.list(packageDirectory)) {
      classFiles = files.filter(f -> f.toString().endsWith(".class")).sorted().toList();
    }
    List<ClassReader> readers = new ArrayList<>();
    for (Path classFile : classFiles) {
      readers.add(new ClassReader(Files.readAllBytes(classFile)));
    }
    return readers;
  }

  /**
   * Returns the length of each method's {@code Code} attribute, keyed by name and descriptor.
   * Abstract and native methods have no {@code Code} attribute and are absent.
   *
   * <p>ASM's visitor API doesn't report this length, so this walks the {@code methods} table of the
   * class file (JVMS 4.1, 4.6, 4.7.3) with ASM's constant-pool-aware readers.
   */
  static Map<String, Integer> codeLengths(ClassReader reader) {
    char[] buffer = new char[reader.getMaxStringLength()];
    // Skip access_flags, this_class, super_class and the interfaces.
    int offset = reader.header + 6;
    offset += 2 + 2 * reader.readUnsignedShort(offset);
    int fields = reader.readUnsignedShort(offset);
    offset += 2;
    for (int i = 0; i < fields; i++) {
      offset = skipAttributes(reader, offset + 6);
    }
    Map<String, Integer> codeLengths = new HashMap<>();
    int methods = reader.readUnsignedShort(offset);
    offset += 2;
    for (int i = 0; i < methods; i++) {
      String key = reader.readUTF8(offset + 2, buffer) + reader.readUTF8(offset + 4, buffer);
      int attributes = reader.readUnsignedShort(offset + 6);
      offset += 8;
      for (int j = 0; j < attributes; j++) {
        if (reader.readUTF8(offset, buffer).equals("Code")) {
          // attribute_name_index, attribute_length, max_stack, max_locals, then code_length.
          codeLengths.put(key, reader.readInt(offset + 10));
        }
        offset += 6 + reader.readInt(offset + 2);
      }
    }
    return codeLengths;
  }

  /** Skips an {@code attributes_count} and the attributes that follow it. */
  private static int skipAttributes(ClassReader reader, int offset) {
    int attributes = reader.readUnsignedShort(offset);
    offset += 2;
    for (int i = 0; i < attributes; i++) {
      offset += 6 + reader.readInt(offset + 2);
    }
    return offset;
  }
}
