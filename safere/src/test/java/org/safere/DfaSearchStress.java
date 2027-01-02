// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

/** Standalone C2 regression driver for SafeRE #1483. Run each pattern in a fresh JVM. */
public final class DfaSearchStress {
  private DfaSearchStress() {}

  /** Warms two search modes before running repeated UTF-8 finds with an optional final regex. */
  public static void main(String[] args) {
    String prose = sparseProse();

    // Both warm-ups, in this order, matter to the profile C2 sees in Dfa.doSearchInternal.
    Pattern status = Pattern.compile("status=[45][0-9]{2}.*timeout=[0-9]+ms");
    Utf8Input log = utf8("req=1042 status=503 path=/" + "a".repeat(217) + " timeout=42ms");
    long start = System.nanoTime();
    do {
      if (!status.find(log)) {
        throw new AssertionError("Expected a timeout");
      }
    } while (System.nanoTime() - start < MILLISECONDS.toNanos(150));

    Pattern request = Pattern.compile("(?:GET|POST|PUT|DELETE) /[a-z0-9/_-]+ HTTP/1\\.[01]");
    Utf8Input patch = utf8("PATCH /v1/items/42 HTTP/1.1 Host: api.example.test " + "x".repeat(13));
    start = System.nanoTime();
    do {
      if (request.matcher(patch).lookingAt()) {
        throw new AssertionError("Unexpected PATCH match");
      }
    } while (System.nanoTime() - start < MILLISECONDS.toNanos(150));

    String regex = args.length == 0 ? "[A-Za-z]{8,13}[,. ]" : args[0];
    long expected = java.util.regex.Pattern.compile(regex).matcher(prose).results().count();
    Pattern pattern = Pattern.compile(regex);
    Utf8Input input = utf8(prose);
    start = System.nanoTime();
    do {
      Utf8Matcher matcher = pattern.matcher(input);
      int count = 0;
      while (matcher.find()) {
        count++;
      }
      if (count != expected) {
        throw new AssertionError("Expected " + expected + " matches, got " + count);
      }
    } while (System.nanoTime() - start < MILLISECONDS.toNanos(200));
    System.out.println(regex + " matches per pass = " + expected);
  }

  private static Utf8Input utf8(String text) {
    return Utf8Input.trusted(text.getBytes(UTF_8));
  }

  private static String sparseProse() {
    String hit = "Past the Watchtower road, the stonecutting crew met by the creek. ";
    String miss =
        "On the 3rd day, a quiet guide said: \"Keep left by the old mill, then cross at dusk.\""
            + " We did; no one fell in. Warm soup came soon. ";
    String block = hit + miss.repeat(15);
    int length = 32 * 1024;
    return block.repeat(Math.ceilDiv(length, block.length())).substring(0, length);
  }
}
