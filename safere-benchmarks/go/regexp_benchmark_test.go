// Copyright (c) 2026 Eddie Aftandilian. Licensed under the MIT License.
// See LICENSE file in the project root for details.

package main

import (
	"regexp"
	"slices"
	"strings"
	"testing"
)

func TestMaterializedReplacementIsUsedExactly(t *testing.T) {
	re := regexp.MustCompile("(qu|[b-df-hj-np-tv-z]*)([a-z]+)")
	if actual := re.ReplaceAllString("the", "${2}${1}ay"); actual != "ethay" {
		t.Fatalf("replacement result %q, want %q", actual, "ethay")
	}
}

func TestFullMatchIsNotWeakenedByMultilineMode(t *testing.T) {
	re := compileFull("(?m)abc")
	if !re.MatchString("abc") || re.MatchString("abc\nother") {
		t.Fatal("full match did not anchor the complete input")
	}
}

func TestJavaZeroSplitLimitMeansUnlimitedAndDropsTrailingEmptyParts(t *testing.T) {
	re := regexp.MustCompile(",")
	if actual := splitLengthSum(re, "a,b,", 0); actual != 4 {
		t.Fatalf("split length sum %d, want %d", actual, 4)
	}
}

func TestGroupLengthSumCountsUTF8Bytes(t *testing.T) {
	text := "aé有😀,é有😀"
	re := regexp.MustCompile("(a)?(é有😀)")
	total := 0
	for _, match := range re.FindAllStringSubmatchIndex(text, -1) {
		total += groupLengthSum(match, []int{1, 2})
	}
	if total != 19 {
		t.Fatalf("group length sum %d, want 19", total)
	}
}

func TestCaptureBoundsAdvanceAcrossMultibyteEmptyMatches(t *testing.T) {
	re := regexp.MustCompile("")
	var bounds []int
	if actual := captureBounds(re, "a有", []int{0}, false, &bounds); actual != 5 {
		t.Fatalf("start sum %d, want 5", actual)
	}
	want := []int{0, 0, 1, 1, 4, 4}
	if !slices.Equal(bounds, want) {
		t.Fatalf("bounds %v, want %v", bounds, want)
	}
}

func TestCompileAndFindSearchesWithinInput(t *testing.T) {
	loadManifest("../target/benchmark-corpus/manifest.json")
	for _, tc := range []struct {
		input string
		want  bool
	}{
		{"compile.firstFind.wordZ.match", true},
		{"compile.firstFind.wordZ.noMatch", false},
	} {
		search := prepare(planEntry{
			Operation: "compileAndFind",
			Patterns:  []string{"[a-z]+z"},
			Inputs:    []string{tc.input},
		})
		if got := search(); got != tc.want {
			t.Errorf("%s: got %v, want %v", tc.input, got, tc.want)
		}
	}
}

func TestRunnablePatternsCompileAndTimedOperationsPrepare(t *testing.T) {
	plan := loadManifest("../target/benchmark-corpus/manifest.json")
	checked := 0
	prepared := make(map[string]bool)
	for _, entry := range plan.ExecutionPlan.Entries {
		if entry.EngineID != engineID || entry.Status != "runnable" {
			continue
		}
		for _, pattern := range entry.Patterns {
			checked++
			if _, err := regexp.Compile(pattern); err != nil {
				t.Errorf("%s pattern %q: %v", entry.WorkloadID, pattern, err)
			}
		}
		switch entry.Measurement.Mode {
		case "retainedMemory", "singleShotColdStart":
			continue
		}
		// Check dispatch without loading and hashing every workload's inputs.
		if !prepared[entry.Operation] {
			prepare(entry)
			prepared[entry.Operation] = true
		}
	}
	if checked == 0 {
		t.Fatal("no runnable Go patterns in the materialized plan")
	}
}

func TestValidationReportsWrongResultAndPreparationFailure(t *testing.T) {
	entry := planEntry{WorkloadID: "Example.find", Operation: "find", Patterns: []string{"a"}, Expected: &expectedResult{Value: true}}
	for _, pattern := range []string{"a", "("} {
		entry.Patterns[0] = pattern
		err := validateTrial(entry)
		if err == nil || !strings.Contains(err.Error(), "Example.find@"+engineID) {
			t.Fatalf("expected a trial-specific validation failure, got %v", err)
		}
	}
}
