// Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere.crosscheck;

import java.util.Map;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.stream.Stream;

/**
 * The String matcher operations that the crosscheck facade compares against SafeRE's default
 * execution.
 *
 * <p>{@link Oracle#JDK} wraps a {@link java.util.regex.Matcher}; {@link Oracle#SAFERE_NFA} wraps an
 * {@link org.safere.Matcher} for a separately compiled, NFA-only SafeRE pattern.
 */
sealed interface OracleMatcher extends MatchResult {

  boolean matches();

  boolean lookingAt();

  boolean find();

  boolean find(int start);

  String replaceFirst(String replacement);

  String replaceAll(String replacement);

  String replaceFirst(Function<MatchResult, String> replacer);

  String replaceAll(Function<MatchResult, String> replacer);

  void appendReplacement(StringBuilder sb, String replacement);

  void appendTail(StringBuilder sb);

  void appendReplacement(StringBuffer sb, String replacement);

  void appendTail(StringBuffer sb);

  void reset();

  void reset(CharSequence input);

  void region(int start, int end);

  int regionStart();

  int regionEnd();

  boolean hasTransparentBounds();

  void useTransparentBounds(boolean b);

  boolean hasAnchoringBounds();

  void useAnchoringBounds(boolean b);

  void usePattern(OraclePattern pattern);

  MatchResult toMatchResult();

  Stream<MatchResult> results();

  /** A {@link java.util.regex.Matcher} oracle. */
  record Jdk(java.util.regex.Matcher m) implements OracleMatcher {
    @Override
    public boolean matches() {
      return m.matches();
    }

    @Override
    public boolean lookingAt() {
      return m.lookingAt();
    }

    @Override
    public boolean find() {
      return m.find();
    }

    @Override
    public boolean find(int start) {
      return m.find(start);
    }

    @Override
    public int start() {
      return m.start();
    }

    @Override
    public int start(int group) {
      return m.start(group);
    }

    @Override
    public int start(String name) {
      return m.start(name);
    }

    @Override
    public int end() {
      return m.end();
    }

    @Override
    public int end(int group) {
      return m.end(group);
    }

    @Override
    public int end(String name) {
      return m.end(name);
    }

    @Override
    public String group() {
      return m.group();
    }

    @Override
    public String group(int group) {
      return m.group(group);
    }

    @Override
    public String group(String name) {
      return m.group(name);
    }

    @Override
    public int groupCount() {
      return m.groupCount();
    }

    @Override
    public Map<String, Integer> namedGroups() {
      return m.namedGroups();
    }

    @Override
    public boolean hasMatch() {
      return m.hasMatch();
    }

    @Override
    public String replaceFirst(String replacement) {
      return m.replaceFirst(replacement);
    }

    @Override
    public String replaceAll(String replacement) {
      return m.replaceAll(replacement);
    }

    @Override
    public String replaceFirst(Function<MatchResult, String> replacer) {
      return m.replaceFirst(replacer);
    }

    @Override
    public String replaceAll(Function<MatchResult, String> replacer) {
      return m.replaceAll(replacer);
    }

    @Override
    public void appendReplacement(StringBuilder sb, String replacement) {
      m.appendReplacement(sb, replacement);
    }

    @Override
    public void appendTail(StringBuilder sb) {
      m.appendTail(sb);
    }

    @Override
    public void appendReplacement(StringBuffer sb, String replacement) {
      m.appendReplacement(sb, replacement);
    }

    @Override
    public void appendTail(StringBuffer sb) {
      m.appendTail(sb);
    }

    @Override
    public void reset() {
      m.reset();
    }

    @Override
    public void reset(CharSequence input) {
      m.reset(input);
    }

    @Override
    public void region(int start, int end) {
      m.region(start, end);
    }

    @Override
    public int regionStart() {
      return m.regionStart();
    }

    @Override
    public int regionEnd() {
      return m.regionEnd();
    }

    @Override
    public boolean hasTransparentBounds() {
      return m.hasTransparentBounds();
    }

    @Override
    public void useTransparentBounds(boolean b) {
      m.useTransparentBounds(b);
    }

    @Override
    public boolean hasAnchoringBounds() {
      return m.hasAnchoringBounds();
    }

    @Override
    public void useAnchoringBounds(boolean b) {
      m.useAnchoringBounds(b);
    }

    @Override
    public void usePattern(OraclePattern pattern) {
      m.usePattern(((OraclePattern.Jdk) pattern).pattern());
    }

    @Override
    public MatchResult toMatchResult() {
      return m.toMatchResult();
    }

    @Override
    public Stream<MatchResult> results() {
      return m.results();
    }
  }

  /** An {@link org.safere.Matcher} oracle for an NFA-only SafeRE pattern. */
  record SafeRe(org.safere.Matcher m) implements OracleMatcher {
    @Override
    public boolean matches() {
      return m.matches();
    }

    @Override
    public boolean lookingAt() {
      return m.lookingAt();
    }

    @Override
    public boolean find() {
      return m.find();
    }

    @Override
    public boolean find(int start) {
      return m.find(start);
    }

    @Override
    public int start() {
      return m.start();
    }

    @Override
    public int start(int group) {
      return m.start(group);
    }

    @Override
    public int start(String name) {
      return m.start(name);
    }

    @Override
    public int end() {
      return m.end();
    }

    @Override
    public int end(int group) {
      return m.end(group);
    }

    @Override
    public int end(String name) {
      return m.end(name);
    }

    @Override
    public String group() {
      return m.group();
    }

    @Override
    public String group(int group) {
      return m.group(group);
    }

    @Override
    public String group(String name) {
      return m.group(name);
    }

    @Override
    public int groupCount() {
      return m.groupCount();
    }

    @Override
    public Map<String, Integer> namedGroups() {
      return m.namedGroups();
    }

    @Override
    public boolean hasMatch() {
      return m.hasMatch();
    }

    @Override
    public String replaceFirst(String replacement) {
      return m.replaceFirst(replacement);
    }

    @Override
    public String replaceAll(String replacement) {
      return m.replaceAll(replacement);
    }

    @Override
    public String replaceFirst(Function<MatchResult, String> replacer) {
      return m.replaceFirst(replacer);
    }

    @Override
    public String replaceAll(Function<MatchResult, String> replacer) {
      return m.replaceAll(replacer);
    }

    @Override
    public void appendReplacement(StringBuilder sb, String replacement) {
      m.appendReplacement(sb, replacement);
    }

    @Override
    public void appendTail(StringBuilder sb) {
      m.appendTail(sb);
    }

    @Override
    public void appendReplacement(StringBuffer sb, String replacement) {
      m.appendReplacement(sb, replacement);
    }

    @Override
    public void appendTail(StringBuffer sb) {
      m.appendTail(sb);
    }

    @Override
    public void reset() {
      m.reset();
    }

    @Override
    public void reset(CharSequence input) {
      m.reset(input);
    }

    @Override
    public void region(int start, int end) {
      m.region(start, end);
    }

    @Override
    public int regionStart() {
      return m.regionStart();
    }

    @Override
    public int regionEnd() {
      return m.regionEnd();
    }

    @Override
    public boolean hasTransparentBounds() {
      return m.hasTransparentBounds();
    }

    @Override
    public void useTransparentBounds(boolean b) {
      m.useTransparentBounds(b);
    }

    @Override
    public boolean hasAnchoringBounds() {
      return m.hasAnchoringBounds();
    }

    @Override
    public void useAnchoringBounds(boolean b) {
      m.useAnchoringBounds(b);
    }

    @Override
    public void usePattern(OraclePattern pattern) {
      m.usePattern(((OraclePattern.SafeReNfa) pattern).pattern());
    }

    @Override
    public MatchResult toMatchResult() {
      return m.toMatchResult();
    }

    @Override
    public Stream<MatchResult> results() {
      return m.results();
    }
  }
}
