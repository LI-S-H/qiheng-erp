package com.qiheng.erp.search.domain;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SemanticChunkerTest {

    private final SemanticChunker chunker = new SemanticChunker();
    private final ChunkingOptions options = ChunkingOptions.defaults();

    private int tokens(String text) {
        return Math.max(1, text.length());
    }

    @Test
    void sentencesHandleChinesePunctuationDecimalsDatesAndBlankLines() {
        String text = "价格是3.14元，日期为2026-12-29。数量不能为0！\n\n第二段：含小数0.5和分号；保留原标点。";
        List<String> sentences = chunker.sentences(text);
        assertThat(sentences).containsExactly(
                "价格是3.14元，日期为2026-12-29。",
                "数量不能为0！",
                "第二段：含小数0.5和分号；",
                "保留原标点。");
        assertThat(String.join("", sentences)).contains("3.14", "2026-12-29", "0.5", "；");
    }

    @Test
    void shortTextIsReturnedWithInternalBlankLinesAndNoTrimInside() {
        String text = "第一段。\n\n第二段。";
        assertThat(chunker.split(text, 1000, 0, options, this::tokens, null)).containsExactly(text);
    }

    @Test
    void fixedWindowsAreBatchedAndNotCumulativePrefix() {
        String text = "一。二。三。四。五。六。";
        List<String> batches = new ArrayList<>();
        SemanticChunker.Embedder embedder = texts -> {
            batches.addAll(texts);
            List<float[]> vectors = new ArrayList<>();
            for (String value : texts) {
                // 每个窗口按其在窗口中的主题分组映射到稳定方向，累计前缀会得到不同结果。
                vectors.add(value.contains("一") || value.contains("二") ? new float[]{1, 0}
                        : value.contains("三") || value.contains("四") ? new float[]{0, 1}
                        : new float[]{1, 1});
            }
            return vectors;
        };
        List<Double> distances = chunker.distances(text, 2, embedder);
        assertThat(distances).hasSize(5);
        // 边界 S2|S3 左窗含 S1,S2，右窗含 S3,S4，方向正交距离为 1。
        assertThat(batches).contains("一。二。", "三。四。");
        assertThat(distances.get(1)).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-6));
        // 同一固定窗口在相邻边界复用，不全量重复请求。
        long distinct = batches.stream().distinct().count();
        assertThat(distinct).isGreaterThanOrEqualTo(5);
        assertThat(distinct).isLessThanOrEqualTo(7);
    }

    @Test
    void semanticPeakSplitsBeforeLengthLimitAndEmbedderFailureFallsBack() {
        String text = "甲甲甲甲甲。乙乙乙乙乙。丙丙丙丙丙。丁丁丁丁丁。";
        SemanticChunker.Embedder peak = texts -> texts.stream().map(value -> {
            if (value.contains("甲") || value.contains("乙")) {
                return new float[]{1, 0};
            }
            if (value.contains("丙") && !value.contains("乙")) {
                return new float[]{0, 1};
            }
            return new float[]{1, 1};
        }).toList();
        List<String> chunks = chunker.split(text, 12, 0, options, this::tokens, peak);
        assertThat(chunks).hasSizeGreaterThan(1);
        assertThat(chunks).allMatch(chunk -> tokens(chunk) <= 12);
        assertThat(String.join("", chunks)).contains("甲", "丁");
        List<String> fallback = chunker.split(text, 12, 0, options, this::tokens, texts -> {
            throw new IllegalStateException("offline");
        });
        assertThat(fallback).hasSizeGreaterThan(1);
        assertThat(String.join("", fallback)).isEqualTo(text);
    }

    @Test
    void forcedSplitOverlapKeepsCompleteSentencesWithinLimitAndAdvancesCursor() {
        StringBuilder builder = new StringBuilder();
        for (int index = 0; index < 8; index++) {
            builder.append("第").append(index).append("条业务规则说明，用于验证被迫切分时保留完整句子并且游标必须向前推进。");
        }
        String text = builder.toString();
        List<String> chunks = chunker.split(text, 70, 40, options, this::tokens, null);
        assertThat(chunks.size()).isGreaterThan(2);
        assertThat(chunks).allMatch(chunk -> tokens(chunk) <= 70);
        for (int index = 1; index < chunks.size(); index++) {
            assertThat(chunks.get(index)).isNotEqualTo(chunks.get(index - 1));
        }
        assertThat(chunks.getFirst()).endsWith("。");
        assertThat(chunks.getLast()).contains("第7条");
    }

    @Test
    void deterministicAcrossRepeatedRuns() {
        String text = "规则一：先校验库存。规则二：再检查审批。规则三：最后生成出库单。".repeat(20);
        List<String> first = chunker.split(text, 100, 32, options, this::tokens, null);
        List<String> second = chunker.split(text, 100, 32, options, this::tokens, null);
        assertThat(second).containsExactlyElementsOf(first);
        assertThat(first).allMatch(chunk -> tokens(chunk) <= 100);
    }
}
