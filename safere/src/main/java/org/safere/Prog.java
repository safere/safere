// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Portions derived from RE2/J (https://github.com/google/re2j),
// Copyright (c) 2009 The Go Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * A compiled regular expression program. During compilation instructions live in a mutable list of
 * {@link Inst} objects; {@link #freeze()} packs them into a compact flat representation with side
 * tables for multi-value instructions and releases the mutable list.
 *
 * <p>A Prog is produced by compiling a {@link Regexp} AST via Thompson NFA construction. Each
 * instruction represents a state in the NFA.
 */
final class Prog {

  /** Maximum number of instructions representable in the 24-bit packed {@code out} field. */
  static final int MAX_SIZE = 1 << 24;

  // Packed 64-bit instruction layout:
  //   bits  0..23: out (24-bit unsigned successor index, 0 for FAIL/MATCH)
  //   bits 24..28: opCode (InstOp ordinal)
  //   bit      29: FLAG_LAST (last instruction in a flattened list)
  //   bit      30: FLAG_FOLD_CASE (CHAR_RANGE foldCase, or PROGRESS_CHECK nonGreedy)
  //   bit      31: FLAG_EXTRA (sign bit of low 32-bit int; set when payload indexes extra[]:
  //                CHAR_RANGE with lo != hi, or PROGRESS_CHECK)
  //   bits 32..63: payload (signed 32-bit int: out1 for ALT/ALT_MATCH, arg for MATCH/CAPTURE/
  //                EMPTY_WIDTH/LOOP_ENTER, lo for single-rune CHAR_RANGE, extra[] pair offset for
  //                multi-rune CHAR_RANGE and PROGRESS_CHECK, or class-table index for CHAR_CLASS)
  private static final int OUT_MASK = MAX_SIZE - 1;
  private static final long OUT_MASK_LONG = OUT_MASK;
  private static final int OP_SHIFT = 24;
  private static final int OP_MASK = 0x1F;
  private static final long FLAG_LAST = 1L << 29;
  private static final long FLAG_FOLD_CASE = 1L << 30;
  private static final long FLAG_EXTRA = 1L << 31;
  private static final long FLAGS_AND_OP_MASK =
      ((long) OP_MASK << OP_SHIFT) | FLAG_LAST | FLAG_FOLD_CASE | FLAG_EXTRA;
  private static final int ARG_SHIFT = 32;

  private static final long[] EMPTY_PACKED = new long[0];
  private static final InstOp[] INST_OPS = InstOp.values();

  /** Mutable instruction list populated prior to {@link #freeze()}; {@code null} once frozen. */
  List<Inst> instructions;

  private boolean didFlatten;

  /** Packed instructions populated by {@link #freeze()}; {@code null} while mutable. */
  private long[] packed;

  /**
   * Optional sparse side array holding two {@code int}s per entry: {@code [lo, hi]} for {@code
   * CHAR_RANGE} with {@code lo != hi}, and {@code [out1, arg]} for {@code PROGRESS_CHECK}.
   */
  private int[] extra;

  /** Optional SoA side table holding range arrays for {@code CHAR_CLASS} instructions. */
  private int[][] classRanges;

  /**
   * Optional SoA side table holding interleaved {@code [bitmap0, bitmap1]} ASCII bitmaps for {@code
   * CHAR_CLASS} instructions.
   */
  private long[] classBitmaps;

  private int start;
  private int startUnanchored;
  private int numCaptures;
  private boolean anchorStart;
  private boolean anchorEnd;

  /**
   * True when the end anchor was {@code $} (not {@code \z}). When true, the match may end before a
   * trailing {@code \n} at the end of the text, not just at the absolute end. This mirrors JDK's
   * default (non-MULTILINE) {@code $} behavior.
   */
  private boolean dollarAnchorEnd;

  private boolean dollarAnchorUnixLines;

  private boolean reversed;
  private boolean unixLines;
  private boolean lineStartUnixLines;
  private int numLoopRegs;
  private boolean hasGraphemeSemantics;
  private boolean hasGraphemeClusterInstruction;
  private boolean hasSupplementary;
  private boolean hasWordBoundary;
  private boolean hasTextAnchor;
  private boolean hasEmptyWidth;
  private boolean hasPreviousMatchEnd;
  private boolean scalarTailMemoSupported;

  /** Creates an empty program. */
  public Prog() {
    this.instructions = new ArrayList<>();
  }

  private Prog(List<Inst> instructions) {
    this.instructions = instructions;
  }

  /** Creates a copy of another program. */
  public Prog(Prog other) {
    this(other, /* copyInstructions= */ true);
  }

  /**
   * Copies another program's fields. With {@code copyInstructions} false on an unfrozen source, the
   * copy shares the other program's {@link Inst} objects, so it must not modify them.
   */
  private Prog(Prog other, boolean copyInstructions) {
    if (other.packed != null) {
      this.instructions = other.unpackInstructions();
    } else if (copyInstructions) {
      this.instructions = new ArrayList<>(other.instructions.size());
      for (Inst inst : other.instructions) {
        this.instructions.add(new Inst(inst));
      }
    } else {
      this.instructions = new ArrayList<>(other.instructions);
    }
    copyMetadataFrom(other);
  }

  private static Prog copyFrozen(Prog other) {
    Prog copy = new Prog((List<Inst>) null);
    copy.packed = other.packed;
    copy.extra = other.extra;
    copy.classRanges = other.classRanges;
    copy.classBitmaps = other.classBitmaps;
    copy.copyMetadataFrom(other);
    copy.scalarTailMemoSupported = other.scalarTailMemoSupported;
    return copy;
  }

  private void copyMetadataFrom(Prog other) {
    this.didFlatten = other.didFlatten;
    this.start = other.start;
    this.startUnanchored = other.startUnanchored;
    this.numCaptures = other.numCaptures;
    this.anchorStart = other.anchorStart;
    this.anchorEnd = other.anchorEnd;
    this.dollarAnchorEnd = other.dollarAnchorEnd;
    this.dollarAnchorUnixLines = other.dollarAnchorUnixLines;
    this.reversed = other.reversed;
    this.unixLines = other.unixLines;
    this.lineStartUnixLines = other.lineStartUnixLines;
    this.numLoopRegs = other.numLoopRegs;
    this.hasGraphemeSemantics = other.hasGraphemeSemantics;
    this.hasGraphemeClusterInstruction = other.hasGraphemeClusterInstruction;
    this.hasSupplementary = other.hasSupplementary;
    this.hasWordBoundary = other.hasWordBoundary;
    this.hasTextAnchor = other.hasTextAnchor;
    this.hasEmptyWidth = other.hasEmptyWidth;
    this.hasPreviousMatchEnd = other.hasPreviousMatchEnd;
  }

  private static int opCode(long inst) {
    return (int) ((inst >>> OP_SHIFT) & OP_MASK);
  }

  /** Returns the opcode ordinal at {@code index}. Must be called after {@link #freeze()}. */
  int opCode(int index) {
    return opCode(packed[index]);
  }

  /** Returns the opcode at {@code index}. Must be called after {@link #freeze()}. */
  InstOp op(int index) {
    return INST_OPS[opCode(packed[index])];
  }

  /**
   * Returns the primary successor index at {@code index}. Must be called after {@link #freeze()}.
   */
  int out(int index) {
    return (int) packed[index] & OUT_MASK;
  }

  /**
   * Returns the secondary successor index for {@code ALT}, {@code ALT_MATCH}, or {@code
   * PROGRESS_CHECK}. Must be called after {@link #freeze()}.
   */
  @MaxBytecodeSize(
      value = 35,
      reason = "Hot packed-instruction accessor; keep within C2 MaxInlineSize (35).")
  int out1(int index) {
    long inst = packed[index];
    int payload = (int) (inst >>> ARG_SHIFT);
    return (int) inst < 0 ? extra[payload] : payload;
  }

  /**
   * Returns the argument field for {@code MATCH}, {@code CAPTURE}, {@code EMPTY_WIDTH}, {@code
   * LOOP_ENTER}, or {@code PROGRESS_CHECK}. Must be called after {@link #freeze()}.
   */
  @MaxBytecodeSize(
      value = 35,
      reason = "Hot packed-instruction accessor; keep within C2 MaxInlineSize (35).")
  int arg(int index) {
    long inst = packed[index];
    int payload = (int) (inst >>> ARG_SHIFT);
    return (int) inst < 0 ? extra[payload + 1] : payload;
  }

  /**
   * Returns the inclusive low bound of a {@code CHAR_RANGE}. Must be called after {@link
   * #freeze()}.
   */
  @MaxBytecodeSize(
      value = 35,
      reason = "Hot packed-instruction accessor; keep within C2 MaxInlineSize (35).")
  int charRangeLo(int index) {
    long inst = packed[index];
    int payload = (int) (inst >>> ARG_SHIFT);
    return (int) inst < 0 ? extra[payload] : payload;
  }

  /**
   * Returns the inclusive high bound of a {@code CHAR_RANGE}. Must be called after {@link
   * #freeze()}.
   */
  @MaxBytecodeSize(
      value = 35,
      reason = "Hot packed-instruction accessor; keep within C2 MaxInlineSize (35).")
  int charRangeHi(int index) {
    long inst = packed[index];
    int payload = (int) (inst >>> ARG_SHIFT);
    return (int) inst < 0 ? extra[payload + 1] : payload;
  }

  /**
   * Returns the fold-case flag for {@code CHAR_RANGE} (or the non-greedy flag for {@code
   * PROGRESS_CHECK}). Must be called after {@link #freeze()}.
   */
  boolean foldCase(int index) {
    return (packed[index] & FLAG_FOLD_CASE) != 0;
  }

  /**
   * Returns true if {@code index} is the last instruction in a flattened list. Must be called after
   * {@link #freeze()}.
   */
  boolean isLast(int index) {
    return (packed[index] & FLAG_LAST) != 0;
  }

  /**
   * Returns the sorted, disjoint {@code [lo, hi]} range pairs for a {@code CHAR_CLASS} instruction.
   * Callers must not mutate the returned array. Must be called after {@link #freeze()}.
   */
  int[] charClassRanges(int index) {
    return classRanges[(int) (packed[index] >>> ARG_SHIFT)];
  }

  /** Returns the side-table index for a {@code CHAR_CLASS} instruction. */
  int charClassIndex(int index) {
    return (int) (packed[index] >>> ARG_SHIFT);
  }

  /** Returns the ASCII [0..63] bitmap for {@code classIdx}. */
  long charClassBitmap0(int classIdx) {
    return classBitmaps[classIdx << 1];
  }

  /** Returns the ASCII [64..127] bitmap for {@code classIdx}. */
  long charClassBitmap1(int classIdx) {
    return classBitmaps[(classIdx << 1) | 1];
  }

  /** Returns the sorted range pairs for {@code classIdx}. */
  int[] charClassRangesByIndex(int classIdx) {
    return classRanges[classIdx];
  }

  /** Returns true if code point {@code c} matches the {@code CHAR_RANGE} at {@code index}. */
  @MaxBytecodeSize(
      value = 35,
      reason =
          "Keep single-rune exact CHAR_RANGE matching within C2 MaxInlineSize (35) so cold"
              + " CHAR_RANGE branches in BitState/Nfa/Dfa inline unconditionally without blocking"
              + " loop-invariant hoisting.")
  boolean matchesChar(int index, int c) {
    long inst = packed[index];
    if (((int) inst >>> 30) != 0) {
      return matchesCharSlow(inst, c);
    }
    if (c == (int) (inst >>> ARG_SHIFT)) {
      return true;
    }
    return false;
  }

  private boolean matchesCharSlow(long inst, int c) {
    int payload = (int) (inst >>> ARG_SHIFT);
    int lo;
    int hi;
    if ((int) inst >= 0) {
      if (c == payload) {
        return true;
      }
      lo = payload;
      hi = payload;
    } else {
      lo = extra[payload];
      hi = extra[payload + 1];
      if (c >= lo && c <= hi) {
        return true;
      }
    }
    return (inst & FLAG_FOLD_CASE) != 0 && Inst.matchesCharFolded(lo, hi, c);
  }

  /** Returns true if code point {@code cp} matches the {@code CHAR_CLASS} at {@code index}. */
  boolean matchesCharClass(int index, int cp) {
    int classIdx = (int) (packed[index] >>> ARG_SHIFT);
    if ((cp & ~127) == 0) {
      return (classBitmaps[(classIdx << 1) | (cp >>> 6)] & (1L << cp)) != 0;
    }
    return matchesCharClassNonAscii(classIdx, cp);
  }

  private boolean matchesCharClassNonAscii(int classIdx, int cp) {
    return Inst.matchesCharClassRanges(classRanges[classIdx], cp);
  }

  /**
   * Returns true if {@code cp} matches the {@code CHAR_RANGE} or {@code CHAR_CLASS} at {@code
   * index}.
   */
  boolean matchesConsumer(int index, int cp) {
    return opCode(index) == InstOp.OP_CHAR_RANGE
        ? matchesChar(index, cp)
        : matchesCharClass(index, cp);
  }

  /**
   * Returns the instruction at the given index from the mutable instruction list. Used during
   * compilation before the program is frozen.
   */
  Inst mutableInst(int index) {
    return instructions.get(index);
  }

  /** Returns the total number of instructions. */
  public int size() {
    return packed != null ? packed.length : instructions.size();
  }

  /** Returns true if the program has been flattened. */
  public boolean didFlatten() {
    return didFlatten;
  }

  /**
   * Allocates a new instruction at the end of the program and returns its index. Must be called
   * before {@link #freeze()}.
   *
   * @return the index of the newly allocated instruction
   */
  public int allocInst() {
    int index = instructions.size();
    instructions.add(new Inst());
    return index;
  }

  /**
   * Freezes the instruction list into a compact packed layout with optional side tables and
   * releases the mutable list. Must be called once after all instructions have been allocated and
   * initialized (typically at the end of compilation). After freezing, {@link #allocInst()}, {@link
   * #mutableInst(int)}, {@link #flatten()} (unless already flattened), and {@link #freeze()} must
   * not be called afterward.
   */
  public void freeze() {
    if (packed != null) {
      throw new IllegalStateException("program already frozen");
    }
    packFrozen();
  }

  private void packFrozen() {
    List<Inst> source = this.instructions;
    int n = source.size();
    if (n > MAX_SIZE) {
      throw new IllegalStateException(
          "program exceeds maximum size of " + MAX_SIZE + " instructions: " + n);
    }
    boolean graphemeSemantics = false;
    boolean graphemeCluster = false;
    boolean wordBoundary = false;
    boolean textAnchor = anchorStart || anchorEnd;
    boolean emptyWidth = false;
    boolean previousMatchEnd = false;
    boolean scalarTailMemo = true;
    boolean lineStartUnix = true;
    long[] words;
    int[] extraBuf = null;
    int extraCount = 0;
    int[][] rangesBuf = null;
    long[] bitmapsBuf = null;
    int classCount = 0;
    if (n == 0) {
      words = EMPTY_PACKED;
    } else {
      words = new long[n];
      for (int i = 0; i < n; i++) {
        Inst inst = source.get(i);
        int opCode = inst.opCode;
        int out = 0;
        int payload = 0;
        long flags = ((long) opCode << OP_SHIFT) | (inst.last ? FLAG_LAST : 0L);
        switch (opCode) {
          case InstOp.OP_FAIL -> {}
          case InstOp.OP_MATCH -> payload = inst.arg;
          case InstOp.OP_NOP -> out = checkOut(inst.out);
          case InstOp.OP_CAPTURE, InstOp.OP_LOOP_ENTER -> {
            out = checkOut(inst.out);
            payload = inst.arg;
            if (opCode == InstOp.OP_LOOP_ENTER) {
              scalarTailMemo = false;
            }
          }
          case InstOp.OP_EMPTY_WIDTH -> {
            out = checkOut(inst.out);
            int arg = inst.arg;
            payload = arg;
            emptyWidth = true;
            if ((arg & EmptyOp.WORD_BOUNDARIES) != 0) {
              wordBoundary = true;
            }
            if ((arg & EmptyOp.TEXT_ANCHORS) != 0) {
              textAnchor = true;
            }
            if ((arg & EmptyOp.GRAPHEME_BOUNDARIES) != 0) {
              graphemeSemantics = true;
              scalarTailMemo = false;
            }
            if ((arg & EmptyOp.BEGIN_LINE) != 0) {
              lineStartUnix = false;
            }
          }
          case InstOp.OP_PREVIOUS_MATCH_END -> {
            out = checkOut(inst.out);
            previousMatchEnd = true;
            emptyWidth = true;
          }
          case InstOp.OP_GRAPHEME_CLUSTER -> {
            out = checkOut(inst.out);
            graphemeCluster = true;
            graphemeSemantics = true;
            scalarTailMemo = false;
          }
          case InstOp.OP_ALT -> {
            out = checkOut(inst.out);
            payload = inst.out1;
          }
          case InstOp.OP_ALT_MATCH -> {
            out = checkOut(inst.out);
            payload = inst.out1;
            scalarTailMemo = false;
          }
          case InstOp.OP_CHAR_RANGE -> {
            out = checkOut(inst.out);
            if (inst.foldCase) {
              flags |= FLAG_FOLD_CASE;
            }
            if (inst.lo == inst.hi) {
              payload = inst.lo;
            } else {
              flags |= FLAG_EXTRA;
              if (extraBuf == null) {
                extraBuf = new int[2];
              } else if (extraCount == extraBuf.length) {
                extraBuf = Arrays.copyOf(extraBuf, extraBuf.length * 2);
              }
              payload = extraCount;
              extraBuf[extraCount] = inst.lo;
              extraBuf[extraCount + 1] = inst.hi;
              extraCount += 2;
            }
          }
          case InstOp.OP_PROGRESS_CHECK -> {
            out = checkOut(inst.out);
            flags |= FLAG_EXTRA;
            if (inst.foldCase) {
              flags |= FLAG_FOLD_CASE;
            }
            scalarTailMemo = false;
            if (extraBuf == null) {
              extraBuf = new int[2];
            } else if (extraCount == extraBuf.length) {
              extraBuf = Arrays.copyOf(extraBuf, extraBuf.length * 2);
            }
            payload = extraCount;
            extraBuf[extraCount] = inst.out1;
            extraBuf[extraCount + 1] = inst.arg;
            extraCount += 2;
          }
          case InstOp.OP_CHAR_CLASS -> {
            out = checkOut(inst.out);
            if (rangesBuf == null) {
              rangesBuf = new int[1][];
              bitmapsBuf = new long[2];
            } else if (classCount == rangesBuf.length) {
              rangesBuf = Arrays.copyOf(rangesBuf, rangesBuf.length * 2);
              bitmapsBuf = Arrays.copyOf(bitmapsBuf, bitmapsBuf.length * 2);
            }
            payload = classCount;
            rangesBuf[classCount] = inst.ranges;
            bitmapsBuf[classCount * 2] = inst.bitmap0;
            bitmapsBuf[classCount * 2 + 1] = inst.bitmap1;
            classCount++;
          }
          default -> throw new IllegalStateException("unknown opcode: " + opCode);
        }
        words[i] = ((long) payload << ARG_SHIFT) | flags | out;
      }
    }
    this.packed = words;
    this.extra =
        extraCount == 0
            ? null
            : (extraCount == extraBuf.length ? extraBuf : Arrays.copyOf(extraBuf, extraCount));
    this.classRanges =
        classCount == 0
            ? null
            : (classCount == rangesBuf.length ? rangesBuf : Arrays.copyOf(rangesBuf, classCount));
    this.classBitmaps =
        classCount == 0
            ? null
            : (classCount * 2 == bitmapsBuf.length
                ? bitmapsBuf
                : Arrays.copyOf(bitmapsBuf, classCount * 2));
    this.instructions = null;
    this.hasGraphemeSemantics = graphemeSemantics;
    this.hasGraphemeClusterInstruction = graphemeCluster;
    this.hasWordBoundary = wordBoundary;
    this.hasTextAnchor = textAnchor;
    this.hasEmptyWidth = emptyWidth;
    this.hasPreviousMatchEnd = previousMatchEnd;
    this.scalarTailMemoSupported = scalarTailMemo;
    this.lineStartUnixLines = lineStartUnix;
  }

  private static int checkOut(int out) {
    if ((out & ~OUT_MASK) != 0) {
      throw new IllegalStateException("instruction out index exceeds 24 bits: " + out);
    }
    return out;
  }

  private List<Inst> unpackInstructions() {
    int n = packed.length;
    List<Inst> unpacked = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      unpacked.add(unpackInst(i));
    }
    return unpacked;
  }

  private Inst unpackInst(int index) {
    Inst inst = new Inst();
    long word = packed[index];
    int opCode = opCode(word);
    int payload = (int) (word >>> ARG_SHIFT);
    inst.op = INST_OPS[opCode];
    inst.opCode = opCode;
    inst.out = (int) word & OUT_MASK;
    inst.last = (word & FLAG_LAST) != 0;
    switch (opCode) {
      case InstOp.OP_FAIL,
          InstOp.OP_NOP,
          InstOp.OP_PREVIOUS_MATCH_END,
          InstOp.OP_GRAPHEME_CLUSTER -> {}
      case InstOp.OP_MATCH, InstOp.OP_CAPTURE, InstOp.OP_EMPTY_WIDTH, InstOp.OP_LOOP_ENTER ->
          inst.arg = payload;
      case InstOp.OP_ALT, InstOp.OP_ALT_MATCH -> inst.out1 = payload;
      case InstOp.OP_CHAR_RANGE -> {
        if ((word & FLAG_EXTRA) == 0) {
          inst.lo = payload;
          inst.hi = payload;
        } else {
          inst.lo = extra[payload];
          inst.hi = extra[payload + 1];
        }
        inst.foldCase = (word & FLAG_FOLD_CASE) != 0;
      }
      case InstOp.OP_PROGRESS_CHECK -> {
        inst.out1 = extra[payload];
        inst.arg = extra[payload + 1];
        inst.foldCase = (word & FLAG_FOLD_CASE) != 0;
      }
      case InstOp.OP_CHAR_CLASS -> {
        inst.ranges = classRanges[payload];
        inst.bitmap0 = classBitmaps[payload * 2];
        inst.bitmap1 = classBitmaps[payload * 2 + 1];
      }
      default -> throw new IllegalStateException("unknown opcode: " + opCode);
    }
    return inst;
  }

  /** Returns the start instruction index for anchored matching. */
  public int start() {
    return start;
  }

  /** Sets the start instruction index for anchored matching. */
  public void setStart(int start) {
    this.start = start;
  }

  /**
   * Returns the start instruction index for unanchored matching. This typically points to a {@code
   * .*?} loop that skips to the real start.
   */
  public int startUnanchored() {
    return startUnanchored;
  }

  /** Sets the start instruction index for unanchored matching. */
  public void setStartUnanchored(int startUnanchored) {
    this.startUnanchored = startUnanchored;
  }

  /** Returns the number of capturing groups (including the implicit group 0 for the full match). */
  public int numCaptures() {
    return numCaptures;
  }

  /** Sets the number of capturing groups. */
  public void setNumCaptures(int numCaptures) {
    this.numCaptures = numCaptures;
  }

  /** Returns true if the pattern is anchored at the start. */
  public boolean anchorStart() {
    return anchorStart;
  }

  /** Sets whether the pattern is anchored at the start. */
  public void setAnchorStart(boolean anchorStart) {
    this.anchorStart = anchorStart;
  }

  /** Returns true if the pattern is anchored at the end. */
  public boolean anchorEnd() {
    return anchorEnd;
  }

  /** Sets whether the pattern is anchored at the end. */
  public void setAnchorEnd(boolean anchorEnd) {
    this.anchorEnd = anchorEnd;
  }

  /**
   * Returns true if the end anchor was {@code $} (not {@code \z}), meaning the match may end before
   * a trailing newline at the end of the text.
   */
  public boolean dollarAnchorEnd() {
    return dollarAnchorEnd;
  }

  /** Sets whether the end anchor allows a trailing newline. */
  public void setDollarAnchorEnd(boolean dollarAnchorEnd) {
    this.dollarAnchorEnd = dollarAnchorEnd;
  }

  /** Returns the effective line mode of the stripped trailing end anchor. */
  boolean dollarAnchorUnixLines() {
    return dollarAnchorUnixLines;
  }

  /** Sets the effective line mode of the stripped trailing end anchor. */
  void setDollarAnchorUnixLines(boolean unixLines) {
    dollarAnchorUnixLines = unixLines;
  }

  /** Returns true if this program runs in reverse (for finding match starts). */
  public boolean reversed() {
    return reversed;
  }

  /** Sets whether this program runs in reverse. */
  public void setReversed(boolean reversed) {
    this.reversed = reversed;
  }

  /** Returns the number of loop progress-check registers allocated by the compiler. */
  public int numLoopRegs() {
    return numLoopRegs;
  }

  /** Sets the number of loop progress-check registers. */
  public void setNumLoopRegs(int numLoopRegs) {
    this.numLoopRegs = numLoopRegs;
  }

  /**
   * Returns true if Unix lines mode is active. When true, only {@code '\n'} is recognized as a line
   * terminator. When false (default), all JDK line terminators are recognized.
   */
  public boolean unixLines() {
    return unixLines;
  }

  /** Returns whether line-start acceleration can restrict candidates to LF boundaries. */
  boolean lineStartUnixLines() {
    return lineStartUnixLines;
  }

  /** Sets whether Unix lines mode is active. */
  public void setUnixLines(boolean unixLines) {
    this.unixLines = unixLines;
  }

  /**
   * Returns true if the program contains EMPTY_WIDTH instructions with {@link
   * EmptyOp#WORD_BOUNDARY}, {@link EmptyOp#NON_WORD_BOUNDARY}, {@link
   * EmptyOp#UNICODE_WORD_BOUNDARY}, or {@link EmptyOp#UNICODE_NON_WORD_BOUNDARY} flags. The DFA
   * handles these as deferred assertions that are re-expanded when the word-character context is
   * known.
   */
  public boolean hasWordBoundary() {
    return hasWordBoundary;
  }

  /** Returns whether the program contains an assertion, excluding stripped outer anchors. */
  boolean hasEmptyWidth() {
    return hasEmptyWidth;
  }

  /** Returns whether execution needs the operation's fixed previous-match boundary. */
  boolean hasPreviousMatchEnd() {
    return hasPreviousMatchEnd;
  }

  boolean hasTextAnchor() {
    return hasTextAnchor;
  }

  /** Returns true if this program contains grapheme-sensitive matching. */
  boolean hasGraphemeSemantics() {
    return hasGraphemeSemantics;
  }

  /** Returns true if this program contains a consuming {@code \X} instruction. */
  boolean hasGraphemeClusterInstruction() {
    return hasGraphemeClusterInstruction;
  }

  /**
   * Records whether the source pattern uses supplementary/surrogate code-point candidate stepping,
   * matching {@link java.util.regex.Pattern}'s search policy.
   */
  void setHasSupplementary(boolean hasSupplementary) {
    this.hasSupplementary = hasSupplementary;
  }

  /**
   * Returns true if unanchored UTF-16 searches step candidate starts by every UTF-16 code unit,
   * including the low half of an intact surrogate pair.
   */
  boolean searchesEveryUtf16Unit() {
    return hasGraphemeClusterInstruction && !hasSupplementary;
  }

  /**
   * Returns a human-readable dump of the program, useful for debugging.
   *
   * <p>Example output:
   *
   * <pre>
   *   0. char [0x61-0x61] -> 1
   *   1. match 0
   * </pre>
   */
  public String dump() {
    int n = size();
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < n; i++) {
      if (i == start) {
        sb.append('>');
      } else {
        sb.append(' ');
      }
      sb.append(
          String.format(
              Locale.ROOT, "%d. %s\n", i, packed != null ? unpackInst(i) : instructions.get(i)));
    }
    return sb.toString();
  }

  @Override
  public String toString() {
    return String.format(
        Locale.ROOT,
        "Prog{size=%d, start=%d, startUnanchored=%d, captures=%d}",
        size(),
        start,
        startUnanchored,
        numCaptures);
  }

  // ---------------------------------------------------------------------------
  // Program analysis for BitState
  // ---------------------------------------------------------------------------

  // Computed lazily on first use by BitState, possibly by several threads sharing one Pattern. The
  // computation is deterministic, so a racing duplicate computation is harmless, but the analysis
  // must be published through a volatile field so that readers see its arrays' elements.
  private volatile BitStateAnalysis bitStateAnalysis;

  private static final class BitStateAnalysis {
    final boolean[] epsilonCycleAlts;
    final CaptureRune[] captureRunes;
    final LoopEntry[] loopEntries;
    final int[] captureProgressChecks;
    final int[] greedyRunes;
    final LazyRuneLoop[] lazyRuneLoops;

    BitStateAnalysis(
        boolean[] epsilonCycleAlts,
        CaptureRune[] captureRunes,
        LoopEntry[] loopEntries,
        int[] captureProgressChecks,
        int[] greedyRunes,
        LazyRuneLoop[] lazyRuneLoops) {
      this.epsilonCycleAlts = epsilonCycleAlts;
      this.captureRunes = captureRunes;
      this.loopEntries = loopEntries;
      this.captureProgressChecks = captureProgressChecks;
      this.greedyRunes = greedyRunes;
      this.lazyRuneLoops = lazyRuneLoops;
    }
  }

  /**
   * Returns a boolean array indexed by instruction ID. An entry is {@code true} if that instruction
   * is an ALT/ALT_MATCH that participates in an epsilon cycle — a path back to itself through only
   * epsilon transitions (see {@link #epsilonEdgeCount}). Only these ALT instructions need the
   * BitState visited bitmap to prevent infinite loops; other ALTs can be safely revisited from
   * different DFS paths.
   *
   * <p>The result is computed once and cached.
   */
  boolean[] epsilonCycleAlts() {
    return bitStateAnalysis().epsilonCycleAlts;
  }

  /** Returns shared read-only fusion metadata, or null when no sequences can be fused. */
  CaptureRune[] captureRunes() {
    return bitStateAnalysis().captureRunes;
  }

  /** Returns shared entry/check fusion targets, or null when no pairs can be fused. */
  LoopEntry[] loopEntries() {
    return bitStateAnalysis().loopEntries;
  }

  /**
   * Returns shared capture/check fusion target IDs (with {@code -1} for unfused indices), or null
   * when no pairs can be fused.
   */
  int[] captureProgressChecks() {
    return bitStateAnalysis().captureProgressChecks;
  }

  /**
   * Returns consuming body IDs of simple greedy loops (with {@code -1} for non-loop indices), or
   * null when none exist. Each body is the ALT's preferred branch and consumes one rune before
   * jumping directly back to that ALT.
   */
  int[] greedyRunes() {
    return bitStateAnalysis().greedyRunes;
  }

  private int[] computeGreedyRunes(boolean[] reachable) {
    int n = size();
    int[] runes = null;
    for (int i = 0; i < n; i++) {
      int altOp = opCode(i);
      if (reachable[i] && (altOp == InstOp.OP_ALT || altOp == InstOp.OP_ALT_MATCH)) {
        int runeId = out(i);
        int runeOp = opCode(runeId);
        if ((runeOp == InstOp.OP_CHAR_RANGE || runeOp == InstOp.OP_CHAR_CLASS)
            && out(runeId) == i) {
          if (runes == null) {
            runes = new int[n];
            Arrays.fill(runes, -1);
          }
          runes[i] = runeId;
        }
      }
    }
    return runes;
  }

  /** Returns simple lazy character loops with a literal exit, or null if none exist. */
  LazyRuneLoop[] lazyRuneLoops() {
    return bitStateAnalysis().lazyRuneLoops;
  }

  private LazyRuneLoop[] computeLazyRuneLoops(boolean[] reachable) {
    int n = size();
    LazyRuneLoop[] loops = null;
    for (int i = 0; i < n; i++) {
      if (!reachable[i] || opCode(i) != InstOp.OP_ALT) {
        continue;
      }
      int runeId = out1(i);
      int runeOp = opCode(runeId);
      if ((runeOp != InstOp.OP_CHAR_RANGE && runeOp != InstOp.OP_CHAR_CLASS) || out(runeId) != i) {
        continue;
      }
      int exitStart = out(i);
      int exit = exitStart;
      for (int steps = 0; steps < n; steps++) {
        int nextOp = opCode(exit);
        if (nextOp == InstOp.OP_CAPTURE || nextOp == InstOp.OP_NOP) {
          exit = out(exit);
          continue;
        }
        if (nextOp == InstOp.OP_CHAR_RANGE && !foldCase(exit)) {
          int lo = charRangeLo(exit);
          if (lo == charRangeHi(exit) && lo < 128) {
            if (loops == null) {
              loops = new LazyRuneLoop[n];
            }
            loops[i] = new LazyRuneLoop(runeId, lo, exitStart);
          }
        }
        break;
      }
    }
    return loops;
  }

  private BitStateAnalysis bitStateAnalysis() {
    BitStateAnalysis result = bitStateAnalysis;
    if (result == null) {
      boolean[] reachable = computeReachableInstructions();
      CaptureRune[] captures = computeCaptureRunes(reachable);
      result =
          new BitStateAnalysis(
              computeEpsilonCycleAlts(reachable),
              captures,
              computeLoopEntries(reachable, captures),
              computeCaptureProgressChecks(reachable),
              computeGreedyRunes(reachable),
              computeLazyRuneLoops(reachable));
      bitStateAnalysis = result;
    }
    return result;
  }

  // Iterative Tarjan traversal. Start at reachable alternatives, since only those need
  // cycle flags. Each instruction is discovered once and has at most two epsilon edges.
  private boolean[] computeEpsilonCycleAlts(boolean[] reachable) {
    int n = size();
    boolean[] inCycle = new boolean[n];
    // Discovery numbers are positive while on the component stack, then -1 when assigned.
    int[] index = new int[n];
    int[] low = new int[n];
    int[] component = new int[n];
    int[] path = new int[n];
    byte[] nextEdge = new byte[n];
    int serial = 0;
    int componentSize = 0;
    int depth = 0;
    if (WorkCounterConfig.ENABLED) WorkCounter.recordProgramPreparation(n);

    for (int root = 1; root < n; root++) {
      if (!reachable[root] || index[root] != 0 || !isAlternative(opCode(root))) {
        continue;
      }
      path[depth++] = root;
      while (depth > 0) {
        int id = path[depth - 1];
        int currentOp = opCode(id);
        if (index[id] == 0) {
          index[id] = ++serial;
          low[id] = index[id];
          component[componentSize++] = id;
        }
        if (WorkCounterConfig.ENABLED) WorkCounter.recordProgramPreparation(1);
        if (nextEdge[id] < epsilonEdgeCount(currentOp)) {
          int target = nextEdge[id] == 0 ? out(id) : out1(id);
          nextEdge[id]++;
          if (target <= 0 || target >= n || !reachable[target]) {
            continue;
          }
          if (index[target] == 0) {
            path[depth++] = target;
          } else if (index[target] > 0) {
            low[id] = Math.min(low[id], index[target]);
          }
          continue;
        }

        // Return from this DFS frame. A component stays open until its root returns.
        depth--;
        if (depth > 0) {
          int parent = path[depth - 1];
          low[parent] = Math.min(low[parent], low[id]);
        }
        if (low[id] == index[id]) {
          boolean multiple = component[componentSize - 1] != id;
          int member;
          do {
            member = component[--componentSize];
            index[member] = -1;
            inCycle[member] =
                isAlternative(opCode(member))
                    && (multiple || out(member) == member || out1(member) == member);
          } while (member != id);
        }
      }
    }
    return inCycle;
  }

  private static boolean isAlternative(int opCode) {
    return opCode == InstOp.OP_ALT || opCode == InstOp.OP_ALT_MATCH;
  }

  private static int epsilonEdgeCount(int opCode) {
    return switch (opCode) {
      case InstOp.OP_ALT, InstOp.OP_ALT_MATCH -> 2;
      case InstOp.OP_NOP,
          InstOp.OP_CAPTURE,
          InstOp.OP_LOOP_ENTER,
          InstOp.OP_EMPTY_WIDTH,
          InstOp.OP_PREVIOUS_MATCH_END ->
          1;
      default -> 0;
    };
  }

  private CaptureRune[] computeCaptureRunes(boolean[] reachable) {
    int n = size();
    CaptureRune[] fused = null;
    for (int i = 0; i < n; i++) {
      // Discarded fragments may retain unresolved patch-list links instead of successor IDs.
      if (reachable[i] && opCode(i) == InstOp.OP_CAPTURE) {
        int runeId = out(i);
        int runeOp = opCode(runeId);
        if (runeOp == InstOp.OP_CHAR_RANGE || runeOp == InstOp.OP_CHAR_CLASS) {
          int endId = out(runeId);
          if (opCode(endId) == InstOp.OP_CAPTURE) {
            if (fused == null) {
              fused = new CaptureRune[n];
            }
            fused[i] = new CaptureRune(runeId, arg(endId), out(endId));
          }
        }
      }
    }
    return fused;
  }

  private LoopEntry[] computeLoopEntries(boolean[] reachable, CaptureRune[] captures) {
    int n = size();
    LoopEntry[] entries = null;
    for (int i = 0; i < n; i++) {
      if (reachable[i] && opCode(i) == InstOp.OP_LOOP_ENTER) {
        int checkId = out(i);
        int bodyId = out(checkId);
        if (opCode(checkId) == InstOp.OP_PROGRESS_CHECK && arg(checkId) == arg(i) && bodyId != 0) {
          if (entries == null) {
            entries = new LoopEntry[n];
          }
          // Retain the existing capture/consumer/capture fusion when it can do more work.
          if (opCode(bodyId) == InstOp.OP_CAPTURE
              && (captures == null || captures[bodyId] == null)) {
            entries[i] = new LoopEntry(out(bodyId), arg(bodyId));
          } else {
            entries[i] = new LoopEntry(bodyId, -1);
          }
        }
      }
    }
    return entries;
  }

  private int[] computeCaptureProgressChecks(boolean[] reachable) {
    int n = size();
    int[] checks = null;
    for (int i = 0; i < n; i++) {
      if (reachable[i] && opCode(i) == InstOp.OP_CAPTURE) {
        int nextId = out(i);
        if (opCode(nextId) == InstOp.OP_PROGRESS_CHECK) {
          if (checks == null) {
            checks = new int[n];
            Arrays.fill(checks, -1);
          }
          checks[i] = nextId;
        }
      }
    }
    return checks;
  }

  /**
   * Returns instruction reachability from both entry points. Only reachable instructions are
   * guaranteed to have patched successor fields; discarded fragments may retain patch-list links.
   * Grapheme consumption reaches its successor here, but breaks paths in the epsilon-cycle walk.
   */
  private boolean[] computeReachableInstructions() {
    int n = size();
    boolean[] reachable = new boolean[n];
    ArrayDeque<Integer> stack = new ArrayDeque<>();
    addSuccessor(start, reachable, stack);
    addSuccessor(startUnanchored, reachable, stack);

    while (!stack.isEmpty()) {
      int id = stack.pop();
      switch (opCode(id)) {
        case InstOp.OP_ALT, InstOp.OP_ALT_MATCH, InstOp.OP_PROGRESS_CHECK -> {
          addSuccessor(out(id), reachable, stack);
          addSuccessor(out1(id), reachable, stack);
        }
        case InstOp.OP_NOP,
            InstOp.OP_CAPTURE,
            InstOp.OP_LOOP_ENTER,
            InstOp.OP_EMPTY_WIDTH,
            InstOp.OP_PREVIOUS_MATCH_END,
            InstOp.OP_CHAR_RANGE,
            InstOp.OP_CHAR_CLASS,
            InstOp.OP_GRAPHEME_CLUSTER ->
            addSuccessor(out(id), reachable, stack);
        default -> {
          // MATCH and FAIL terminate.
        }
      }
    }
    return reachable;
  }

  private static void addSuccessor(int id, boolean[] reachable, ArrayDeque<Integer> stack) {
    if (id > 0 && id < reachable.length && !reachable[id]) {
      reachable[id] = true;
      stack.push(id);
    }
  }

  private static final class PredecessorGraph {
    final int[] head;
    int[] nextEdge;
    int[] predInst;
    int edgeCount;

    PredecessorGraph(int ninst) {
      head = new int[ninst];
      Arrays.fill(head, -1);
      int cap = Math.max(16, ninst / 2);
      nextEdge = new int[cap];
      predInst = new int[cap];
    }

    void addPredecessor(int to, int from) {
      if (to < 0 || to >= head.length) {
        return;
      }
      if (edgeCount == nextEdge.length) {
        int newCap = nextEdge.length * 2;
        nextEdge = Arrays.copyOf(nextEdge, newCap);
        predInst = Arrays.copyOf(predInst, newCap);
      }
      int edge = edgeCount++;
      predInst[edge] = from;
      nextEdge[edge] = head[to];
      head[to] = edge;
    }
  }

  /**
   * Returns a flattened, frozen copy of this program, leaving this program unchanged. When already
   * flattened and frozen, reuses the immutable packed storage directly; when frozen and
   * unflattened, flattens directly from the packed representation into a new frozen program without
   * unpacking temporary {@link Inst} objects.
   */
  Prog flattenedCopy() {
    if (packed != null) {
      return didFlatten ? copyFrozen(this) : new FrozenFlattener(this).flatten();
    }
    Prog copy = new Prog(this, /* copyInstructions= */ false);
    copy.freeze();
    return didFlatten ? copy : new FrozenFlattener(copy).flatten();
  }

  /** Whether ordinary scalar NFA execution can use this program's flattened representation. */
  boolean supportsFlatNfa() {
    return supportsScalarTailMemo() && !hasPreviousMatchEnd;
  }

  /** Whether a queued instruction can determine acceptance independently of the other threads. */
  boolean supportsScalarTailMemo() {
    // The compiler assigns loop registers after freeze().
    return scalarTailMemoSupported && numLoopRegs == 0;
  }

  /**
   * Flattens epsilon structure in place, or does nothing if already flattened. Must be called
   * before {@link #freeze()} when unflattened.
   */
  public void flatten() {
    if (didFlatten) {
      return;
    }
    if (packed != null) {
      throw new IllegalStateException("cannot flatten frozen program");
    }
    Prog temp = new Prog(this, /* copyInstructions= */ false);
    temp.freeze();
    Prog flat = new FrozenFlattener(temp).flatten();
    this.instructions = flat.unpackInstructions();
    this.start = flat.start;
    this.startUnanchored = flat.startUnanchored;
    this.didFlatten = true;
  }

  /**
   * Flattens a frozen program directly from its packed representation into a new frozen program
   * without allocating temporary {@link Inst} objects.
   */
  private static final class FrozenFlattener {
    private static final int NO_PRED = 0;
    private static final int MULTI_PRED = -1;
    private static final int NOP_PRED = -2;

    private final Prog source;
    private final long[] srcPacked;
    private final int[] srcExtra;
    private final int[] rootmap;
    private final IntArrayList roots;
    private final boolean[] reachable;
    private final IntArrayList reachableList;
    private final IntArrayList stack;
    // Per-instruction epsilon predecessor state from Pass 1:
    //   NO_PRED (0): no epsilon predecessor recorded yet
    //   pred + 1 (> 0): single ALT/ALT_MATCH predecessor pred
    //   NOP_PRED (-2): only NOP predecessor(s) recorded
    //   MULTI_PRED (-1): ALT/ALT_MATCH plus another distinct epsilon predecessor; all ALT/ALT_MATCH
    //     predecessors are recorded in predecessors and the instruction is tracked in
    //     multiPredNodes.
    private final int[] firstPred;

    private PredecessorGraph predecessors;
    private IntArrayList multiPredNodes;
    private long[] flatWords;
    private int flatSize;
    private int reachableRangeExtraPairs;
    private int reachableClasses;
    private int emittedRangeExtraCount;
    private int emittedProgressCheckCount;
    private int emittedClassCount;

    private boolean graphemeSemantics;
    private boolean graphemeCluster;
    private boolean wordBoundary;
    private boolean textAnchor;
    private boolean emptyWidth;
    private boolean previousMatchEnd;
    private boolean scalarTailMemo;
    private boolean lineStartUnix;

    FrozenFlattener(Prog source) {
      this.source = source;
      this.srcPacked = source.packed;
      this.srcExtra = source.extra;
      int ninst = srcPacked.length;
      this.rootmap = new int[ninst];
      Arrays.fill(this.rootmap, -1);
      this.roots = new IntArrayList(ninst);
      this.reachable = new boolean[ninst];
      int scratchCap = Math.min(ninst, 64);
      this.reachableList = new IntArrayList(scratchCap);
      this.stack = new IntArrayList(scratchCap);
      this.firstPred = new int[ninst];
      this.textAnchor = source.anchorStart || source.anchorEnd;
      this.scalarTailMemo = true;
      this.lineStartUnix = true;
    }

    Prog flatten() {
      int ninst = srcPacked.length;

      // Pass 1: Mark successor roots and epsilon predecessors.
      boolean allInitialRootsVisited = markSuccessors();

      // Pass 2: Mark dominator roots by working backwards, skipped when no non-root can be
      // promoted.
      if (needsDominatorPass(allInitialRootsVisited)) {
        int[] sortedRoots = roots.toArray();
        Arrays.sort(sortedRoots);
        for (int i = sortedRoots.length - 1; i >= 0; i--) {
          markDominator(sortedRoots[i]);
        }
      }

      // Pass 3: Emit flattened lists directly as packed words with outs holding root IDs.
      int rootCount = roots.size();
      int[] flatmap = new int[rootCount];
      flatWords = new long[Math.max(1, ninst)];
      for (int r = 0; r < rootCount; r++) {
        flatmap[r] = flatSize;
        emitList(roots.get(r));
        flatWords[flatSize - 1] |= FLAG_LAST;
      }

      // Pass 4: Remap outs from root IDs to flat IDs and share or compact side tables.
      boolean shareExtra =
          emittedProgressCheckCount == 0
              && emittedRangeExtraCount > 0
              && srcExtra != null
              && reachableRangeExtraPairs == (srcExtra.length >>> 1);
      int[] flatExtra;
      if (emittedRangeExtraCount == 0 && emittedProgressCheckCount == 0) {
        flatExtra = null;
      } else if (shareExtra) {
        flatExtra = srcExtra;
      } else {
        flatExtra = new int[(emittedRangeExtraCount + emittedProgressCheckCount) * 2];
      }

      int[][] srcClassRanges = source.classRanges;
      long[] srcClassBitmaps = source.classBitmaps;
      boolean shareClasses =
          emittedClassCount > 0
              && srcClassRanges != null
              && reachableClasses == srcClassRanges.length;
      int[][] flatClassRanges;
      long[] flatClassBitmaps;
      if (emittedClassCount == 0) {
        flatClassRanges = null;
        flatClassBitmaps = null;
      } else if (shareClasses) {
        flatClassRanges = srcClassRanges;
        flatClassBitmaps = srcClassBitmaps;
      } else {
        flatClassRanges = new int[emittedClassCount][];
        flatClassBitmaps = new long[emittedClassCount * 2];
      }

      if ((flatExtra == null || shareExtra) && (flatClassRanges == null || shareClasses)) {
        for (int i = 0; i < flatSize; i++) {
          long word = flatWords[i];
          int op = opCode(word);
          if (op != InstOp.OP_ALT_MATCH && op != InstOp.OP_MATCH && op != InstOp.OP_FAIL) {
            flatWords[i] = (word & ~OUT_MASK_LONG) | flatmap[(int) word & OUT_MASK];
          }
        }
      } else {
        int dstExtra = 0;
        int dstClass = 0;
        for (int i = 0; i < flatSize; i++) {
          long word = flatWords[i];
          int op = opCode(word);
          if (op == InstOp.OP_ALT_MATCH || op == InstOp.OP_MATCH || op == InstOp.OP_FAIL) {
            continue;
          }
          int out = flatmap[(int) word & OUT_MASK];
          if (op == InstOp.OP_PROGRESS_CHECK) {
            int srcIdx = (int) (word >>> ARG_SHIFT);
            flatExtra[dstExtra] = flatmap[rootmap[srcExtra[srcIdx]]];
            flatExtra[dstExtra + 1] = srcExtra[srcIdx + 1];
            flatWords[i] = ((long) dstExtra << ARG_SHIFT) | (word & FLAGS_AND_OP_MASK) | out;
            dstExtra += 2;
          } else if (op == InstOp.OP_CHAR_RANGE && (word & FLAG_EXTRA) != 0 && !shareExtra) {
            int srcIdx = (int) (word >>> ARG_SHIFT);
            flatExtra[dstExtra] = srcExtra[srcIdx];
            flatExtra[dstExtra + 1] = srcExtra[srcIdx + 1];
            flatWords[i] = ((long) dstExtra << ARG_SHIFT) | (word & FLAGS_AND_OP_MASK) | out;
            dstExtra += 2;
          } else if (op == InstOp.OP_CHAR_CLASS && !shareClasses) {
            int srcIdx = (int) (word >>> ARG_SHIFT);
            flatClassRanges[dstClass] = srcClassRanges[srcIdx];
            flatClassBitmaps[dstClass * 2] = srcClassBitmaps[srcIdx * 2];
            flatClassBitmaps[dstClass * 2 + 1] = srcClassBitmaps[srcIdx * 2 + 1];
            flatWords[i] = ((long) dstClass << ARG_SHIFT) | (word & FLAGS_AND_OP_MASK) | out;
            dstClass++;
          } else {
            flatWords[i] = (word & ~OUT_MASK_LONG) | out;
          }
        }
      }

      Prog flat = new Prog((List<Inst>) null);
      flat.copyMetadataFrom(source);
      flat.didFlatten = true;
      flat.startUnanchored = flatmap[rootmap[source.startUnanchored]];
      flat.start = flatmap[rootmap[source.start]];
      flat.packed = flatSize == flatWords.length ? flatWords : Arrays.copyOf(flatWords, flatSize);
      flat.extra = flatExtra;
      flat.classRanges = flatClassRanges;
      flat.classBitmaps = flatClassBitmaps;
      flat.hasGraphemeSemantics = graphemeSemantics;
      flat.hasGraphemeClusterInstruction = graphemeCluster;
      flat.hasWordBoundary = wordBoundary;
      flat.hasTextAnchor = textAnchor;
      flat.hasEmptyWidth = emptyWidth;
      flat.hasPreviousMatchEnd = previousMatchEnd;
      flat.scalarTailMemoSupported = scalarTailMemo;
      flat.lineStartUnixLines = lineStartUnix;
      return flat;
    }

    private void addRoot(int id) {
      if (rootmap[id] == -1) {
        rootmap[id] = roots.size();
        roots.add(id);
      }
    }

    private PredecessorGraph ensurePredecessors() {
      if (predecessors == null) {
        int ninst = srcPacked.length;
        predecessors = new PredecessorGraph(ninst);
        multiPredNodes = new IntArrayList(Math.min(ninst, 16));
      }
      return predecessors;
    }

    private void recordAltPred(int to, int from) {
      if (to < 0 || to >= firstPred.length) {
        return;
      }
      int existing = firstPred[to];
      int encoded = from + 1;
      if (existing == NO_PRED) {
        firstPred[to] = encoded;
      } else if (existing == MULTI_PRED) {
        predecessors.addPredecessor(to, from);
      } else if (existing != encoded) {
        PredecessorGraph graph = ensurePredecessors();
        if (existing > NO_PRED) {
          graph.addPredecessor(to, existing - 1);
        }
        graph.addPredecessor(to, from);
        firstPred[to] = MULTI_PRED;
        multiPredNodes.add(to);
      }
    }

    private void recordNopPred(int to) {
      if (to < 0 || to >= firstPred.length) {
        return;
      }
      int existing = firstPred[to];
      if (existing == NO_PRED) {
        firstPred[to] = NOP_PRED;
      } else if (existing > NO_PRED) {
        ensurePredecessors().addPredecessor(to, existing - 1);
        firstPred[to] = MULTI_PRED;
        multiPredNodes.add(to);
      }
    }

    private boolean needsDominatorPass(boolean allInitialRootsVisited) {
      if (allInitialRootsVisited) {
        if (predecessors == null) {
          return false;
        }
        for (int i = 0; i < multiPredNodes.size(); i++) {
          if (rootmap[multiPredNodes.get(i)] == -1) {
            return true;
          }
        }
        return false;
      }
      for (int id = 0; id < firstPred.length; id++) {
        int pred = firstPred[id];
        if (pred > NO_PRED) {
          ensurePredecessors().addPredecessor(id, pred - 1);
        }
      }
      return predecessors != null;
    }

    private boolean markSuccessors() {
      // Mark the kInstFail instruction, then startUnanchored and start.
      addRoot(0);
      addRoot(source.startUnanchored);
      addRoot(source.start);

      stack.clear();
      stack.add(source.startUnanchored);

      int nextId = -1;
      while (!stack.isEmpty() || nextId != -1) {
        int id = nextId;
        if (id == -1) {
          id = stack.removeLast();
        } else {
          nextId = -1;
        }

        if (reachable[id]) {
          continue;
        }
        reachable[id] = true;
        if (WorkCounterConfig.ENABLED) WorkCounter.recordProgramPreparation(1);

        long word = srcPacked[id];
        int op = opCode(word);
        switch (op) {
          case InstOp.OP_ALT, InstOp.OP_ALT_MATCH -> {
            int out = (int) word & OUT_MASK;
            int out1 = (int) (word >>> ARG_SHIFT);
            recordAltPred(out, id);
            recordAltPred(out1, id);
            stack.add(out1);
            nextId = out;
          }
          case InstOp.OP_CHAR_RANGE,
              InstOp.OP_CHAR_CLASS,
              InstOp.OP_CAPTURE,
              InstOp.OP_LOOP_ENTER,
              InstOp.OP_EMPTY_WIDTH,
              InstOp.OP_PREVIOUS_MATCH_END,
              InstOp.OP_GRAPHEME_CLUSTER -> {
            if (op == InstOp.OP_CHAR_RANGE && (word & FLAG_EXTRA) != 0) {
              reachableRangeExtraPairs++;
            } else if (op == InstOp.OP_CHAR_CLASS) {
              reachableClasses++;
            }
            int out = (int) word & OUT_MASK;
            addRoot(out);
            nextId = out;
          }
          case InstOp.OP_PROGRESS_CHECK -> {
            int out = (int) word & OUT_MASK;
            int out1 = srcExtra[(int) (word >>> ARG_SHIFT)];
            addRoot(out);
            addRoot(out1);
            stack.add(out1);
            nextId = out;
          }
          case InstOp.OP_NOP -> {
            int out = (int) word & OUT_MASK;
            recordNopPred(out);
            nextId = out;
          }
          case InstOp.OP_MATCH, InstOp.OP_FAIL -> {
            // terminates
          }
          default -> throw new IllegalStateException("unknown opcode: " + op);
        }
      }

      boolean allInitialRootsVisited =
          reachable[source.start] && (opCode(srcPacked[0]) == InstOp.OP_FAIL || reachable[0]);
      Arrays.fill(reachable, false);
      return allInitialRootsVisited;
    }

    private void markDominator(int root) {
      reachableList.clear();
      stack.clear();
      stack.add(root);

      int nextId = -1;
      while (!stack.isEmpty() || nextId != -1) {
        int id = nextId;
        if (id == -1) {
          id = stack.removeLast();
        } else {
          nextId = -1;
        }

        if (reachable[id]) {
          continue;
        }
        reachable[id] = true;
        reachableList.add(id);
        if (WorkCounterConfig.ENABLED) WorkCounter.recordProgramPreparation(1);

        if (id != root && rootmap[id] != -1) {
          continue;
        }

        long word = srcPacked[id];
        int op = opCode(word);
        switch (op) {
          case InstOp.OP_ALT, InstOp.OP_ALT_MATCH -> {
            stack.add((int) (word >>> ARG_SHIFT));
            nextId = (int) word & OUT_MASK;
          }
          case InstOp.OP_NOP -> nextId = (int) word & OUT_MASK;
          default -> {
            // Leaf/non-epsilon
          }
        }
      }

      for (int idx = 0; idx < reachableList.size(); idx++) {
        int i = reachableList.get(idx);
        // An existing root cannot be promoted again. A bounded repeat can reach the same
        // exit from every optional branch, with one predecessor per branch.
        if (rootmap[i] != -1) {
          continue;
        }
        for (int edge = predecessors.head[i]; edge != -1; edge = predecessors.nextEdge[edge]) {
          int pred = predecessors.predInst[edge];
          if (WorkCounterConfig.ENABLED) WorkCounter.recordProgramPreparation(1);
          if (!reachable[pred]) {
            rootmap[i] = roots.size();
            roots.add(i);
            break;
          }
        }
      }

      for (int idx = 0; idx < reachableList.size(); idx++) {
        reachable[reachableList.get(idx)] = false;
      }
    }

    private void emitList(int root) {
      reachableList.clear();
      stack.clear();
      stack.add(root);

      int nextId = -1;
      while (!stack.isEmpty() || nextId != -1) {
        int id = nextId;
        if (id == -1) {
          id = stack.removeLast();
        } else {
          nextId = -1;
        }

        if (reachable[id]) {
          continue;
        }
        reachable[id] = true;
        reachableList.add(id);
        if (WorkCounterConfig.ENABLED) WorkCounter.recordProgramPreparation(1);

        if (id != root && rootmap[id] != -1) {
          appendWord(((long) InstOp.OP_NOP << OP_SHIFT) | rootmap[id]);
          continue;
        }

        long word = srcPacked[id];
        int op = opCode(word);
        switch (op) {
          case InstOp.OP_ALT -> {
            stack.add((int) (word >>> ARG_SHIFT));
            nextId = (int) word & OUT_MASK;
          }
          case InstOp.OP_ALT_MATCH -> {
            int out = flatSize;
            int out1 = flatSize + 1;
            appendWord(
                ((long) out1 << ARG_SHIFT)
                    | ((long) InstOp.OP_ALT_MATCH << OP_SHIFT)
                    | checkOut(out));
            scalarTailMemo = false;
            stack.add((int) (word >>> ARG_SHIFT));
            nextId = (int) word & OUT_MASK;
          }
          case InstOp.OP_NOP -> nextId = (int) word & OUT_MASK;
          case InstOp.OP_CAPTURE -> emitWithRootOut(word);
          case InstOp.OP_LOOP_ENTER -> {
            scalarTailMemo = false;
            emitWithRootOut(word);
          }
          case InstOp.OP_EMPTY_WIDTH -> {
            int arg = (int) (word >>> ARG_SHIFT);
            emptyWidth = true;
            if ((arg & EmptyOp.WORD_BOUNDARIES) != 0) {
              wordBoundary = true;
            }
            if ((arg & EmptyOp.TEXT_ANCHORS) != 0) {
              textAnchor = true;
            }
            if ((arg & EmptyOp.GRAPHEME_BOUNDARIES) != 0) {
              graphemeSemantics = true;
              scalarTailMemo = false;
            }
            if ((arg & EmptyOp.BEGIN_LINE) != 0) {
              lineStartUnix = false;
            }
            emitWithRootOut(word);
          }
          case InstOp.OP_PREVIOUS_MATCH_END -> {
            previousMatchEnd = true;
            emptyWidth = true;
            emitWithRootOut(word);
          }
          case InstOp.OP_GRAPHEME_CLUSTER -> {
            graphemeCluster = true;
            graphemeSemantics = true;
            scalarTailMemo = false;
            emitWithRootOut(word);
          }
          case InstOp.OP_CHAR_RANGE -> {
            if ((word & FLAG_EXTRA) != 0) {
              emittedRangeExtraCount++;
            }
            emitWithRootOut(word);
          }
          case InstOp.OP_CHAR_CLASS -> {
            emittedClassCount++;
            emitWithRootOut(word);
          }
          case InstOp.OP_PROGRESS_CHECK -> {
            emittedProgressCheckCount++;
            scalarTailMemo = false;
            emitWithRootOut(word);
          }
          case InstOp.OP_MATCH, InstOp.OP_FAIL -> appendWord(word & ~FLAG_LAST);
          default -> throw new IllegalStateException("unknown opcode: " + op);
        }
      }

      for (int idx = 0; idx < reachableList.size(); idx++) {
        reachable[reachableList.get(idx)] = false;
      }
    }

    private void emitWithRootOut(long word) {
      int outRoot = rootmap[(int) word & OUT_MASK];
      appendWord((word & ~(FLAG_LAST | OUT_MASK_LONG)) | (outRoot & OUT_MASK_LONG));
    }

    private void appendWord(long word) {
      if (flatSize == flatWords.length) {
        if (flatSize >= MAX_SIZE) {
          throw new IllegalStateException(
              "program exceeds maximum size of " + MAX_SIZE + " instructions");
        }
        flatWords = Arrays.copyOf(flatWords, Math.min(MAX_SIZE, flatWords.length * 2));
      }
      flatWords[flatSize++] = word;
    }
  }
}
