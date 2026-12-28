package com.qiheng.erp.search.domain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;

/**
 * 长正文语义切片器。
 *
 * <p>先按中文标点、换行和代码/表格行保留原文边界分句，再以固定左右窗口比较相邻文本块向量，
 * 结合距离分布分位点和局部峰值选择切断点；语义服务不可用或候选不足时按自然段、句子、
 * 分句和最终长度兜底。模块不反向依赖 erp-ai，向量与 token 计数均由调用方注入。</p>
 */
public final class SemanticChunker {

    /** 注入的批量向量能力；返回顺序必须与输入一致。 */
    @FunctionalInterface
    public interface Embedder {
        List<float[]> embed(List<String> texts);
    }

    /**
     * 按配置上限切分正文。
     *
     * @param text         待切分正文
     * @param maxTokens    单块最大估算 token
     * @param overlapMax   被迫切开同一知识点时最大重叠 token，0 表示不重叠
     * @param options      窗口和分位点配置
     * @param tokenCounter token 估算函数
     * @param embedder     可选向量服务，null 或失败时使用确定性兜底
     * @return 保持原文顺序和内部空白的文本块
     */
    public List<String> split(String text, int maxTokens, int overlapMax, ChunkingOptions options,
                              ToIntFunction<String> tokenCounter, Embedder embedder) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        if (maxTokens < 1) {
            throw new IllegalArgumentException("maxTokens 必须大于零");
        }
        if (overlapMax < 0 || overlapMax > maxTokens) {
            throw new IllegalArgumentException("overlapMax 必须在 0 到 maxTokens 之间");
        }
        String normalized = text.strip();
        if (normalized.isEmpty()) {
            return List.of();
        }
        List<Unit> units = sentenceUnits(normalized);
        if (units.isEmpty()) {
            return List.of(normalized);
        }
        int totalTokens = tokenCounter.applyAsInt(normalized);
        if (totalTokens <= maxTokens) {
            return List.of(normalized);
        }
        List<Integer> unitTokens = new ArrayList<>(units.size());
        for (Unit unit : units) {
            unitTokens.add(Math.max(1, tokenCounter.applyAsInt(unit.text(normalized))));
        }
        List<Double> distances = distances(normalized, units, options.semanticWindowSize(), embedder);
        boolean[] peak = localPeaks(distances, options.semanticPercentile());
        return splitUnits(normalized, units, unitTokens, distances, peak, maxTokens, overlapMax, tokenCounter);
    }

    /**
     * 计算相邻句子边界的左右窗口距离，供参数研究和测试使用。
     *
     * @return 长度等于句子数减一；无法计算或语义不可用时元素为 null
     */
    public List<Double> distances(String text, int windowSize, Embedder embedder) {
        String normalized = text == null ? "" : text.strip();
        List<Unit> units = sentenceUnits(normalized);
        return distances(normalized, units, windowSize, embedder);
    }

    /** 按标点和换行切分，单元连续覆盖原文，不丢字符。 */
    public List<String> sentences(String text) {
        String normalized = text == null ? "" : text;
        List<Unit> units = sentenceUnits(normalized);
        List<String> sentences = new ArrayList<>(units.size());
        for (Unit unit : units) {
            String value = unit.text(normalized).strip();
            if (!value.isEmpty()) {
                sentences.add(value);
            }
        }
        return sentences;
    }

    private List<Double> distances(String text, List<Unit> units, int windowSize, Embedder embedder) {
        int size = units.size();
        List<Double> result = new ArrayList<>(Math.max(0, size - 1));
        if (size <= 1) {
            return result;
        }
        if (embedder == null) {
            for (int index = 0; index < size - 1; index++) {
                result.add(null);
            }
            return result;
        }
        int halfWidth = Math.max(1, windowSize);
        List<String> windowTexts = new ArrayList<>();
        List<Integer> leftIndex = new ArrayList<>();
        List<Integer> rightIndex = new ArrayList<>();
        Map<String, Integer> unique = new HashMap<>();
        for (int boundary = 1; boundary < size; boundary++) {
            int leftStart = Math.max(0, boundary - halfWidth);
            int rightEnd = Math.min(size, boundary + halfWidth);
            String left = text.substring(units.get(leftStart).start(), units.get(boundary - 1).end()).strip();
            String right = text.substring(units.get(boundary).start(), units.get(rightEnd - 1).end()).strip();
            leftIndex.add(intern(unique, windowTexts, left));
            rightIndex.add(intern(unique, windowTexts, right));
        }
        List<float[]> vectors;
        try {
            vectors = embedder.embed(List.copyOf(windowTexts));
        } catch (RuntimeException error) {
            vectors = null;
        }
        if (vectors == null || vectors.size() != windowTexts.size()) {
            for (int index = 0; index < size - 1; index++) {
                result.add(null);
            }
            return result;
        }
        for (int boundary = 0; boundary < size - 1; boundary++) {
            float[] left = vectors.get(leftIndex.get(boundary));
            float[] right = vectors.get(rightIndex.get(boundary));
            Double distance = cosineDistance(left, right);
            result.add(distance);
        }
        return result;
    }

    private static int intern(Map<String, Integer> unique, List<String> values, String value) {
        Integer existing = unique.get(value);
        if (existing != null) {
            return existing;
        }
        int index = values.size();
        values.add(value);
        unique.put(value, index);
        return index;
    }

    private static Double cosineDistance(float[] left, float[] right) {
        if (left == null || right == null || left.length == 0 || left.length != right.length) {
            return null;
        }
        double dot = 0;
        double leftNorm = 0;
        double rightNorm = 0;
        for (int index = 0; index < left.length; index++) {
            float a = left[index];
            float b = right[index];
            if (!Float.isFinite(a) || !Float.isFinite(b)) {
                return null;
            }
            dot += a * b;
            leftNorm += a * a;
            rightNorm += b * b;
        }
        if (leftNorm == 0 || rightNorm == 0) {
            return null;
        }
        double cosine = dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
        double distance = 1.0 - cosine;
        return Double.isFinite(distance) ? Math.max(0.0, distance) : null;
    }

    private boolean[] localPeaks(List<Double> distances, double percentile) {
        boolean[] peaks = new boolean[distances.size()];
        List<Double> finite = new ArrayList<>();
        for (Double distance : distances) {
            if (distance != null && Double.isFinite(distance)) {
                finite.add(distance);
            }
        }
        if (finite.isEmpty()) {
            return peaks;
        }
        finite.sort(Double::compareTo);
        double threshold = quantile(finite, percentile);
        for (int index = 0; index < distances.size(); index++) {
            Double value = distances.get(index);
            if (value == null) {
                continue;
            }
            double left = index == 0 ? Double.NEGATIVE_INFINITY : valueOrMinusInfinity(distances.get(index - 1));
            double right = index == distances.size() - 1 ? Double.NEGATIVE_INFINITY
                    : valueOrMinusInfinity(distances.get(index + 1));
            peaks[index] = value >= threshold && value >= left && value >= right;
        }
        return peaks;
    }

    private static double valueOrMinusInfinity(Double value) {
        return value == null ? Double.NEGATIVE_INFINITY : value;
    }

    private static double quantile(List<Double> sorted, double percentile) {
        if (sorted.isEmpty()) {
            return 0;
        }
        double position = percentile * (sorted.size() - 1);
        int lower = (int) Math.floor(position);
        int upper = (int) Math.ceil(position);
        if (lower == upper) {
            return sorted.get(lower);
        }
        double weight = position - lower;
        return sorted.get(lower) * (1 - weight) + sorted.get(upper) * weight;
    }

    private List<String> splitUnits(String text, List<Unit> units, List<Integer> unitTokens,
                                    List<Double> distances, boolean[] peaks, int maxTokens, int overlapMax,
                                    ToIntFunction<String> tokenCounter) {
        List<String> chunks = new ArrayList<>();
        int consume = 0;
        int chunkStart = 0;
        int carriedTokens = 0;
        int size = units.size();
        while (consume < size) {
            int tokens = carriedTokens;
            carriedTokens = 0;
            int end = consume;
            while (end < size) {
                int next = unitTokens.get(end);
                if (tokens + next > maxTokens && end > consume) {
                    break;
                }
                if (tokens + next > maxTokens && end == consume) {
                    // 单个句子超过上限，按分句和长度兜底切分后继续。
                    List<String> fallback = splitOversizeUnit(units.get(end).text(text).strip(), maxTokens,
                            tokenCounter);
                    chunks.addAll(fallback);
                    consume = end + 1;
                    chunkStart = consume;
                    carriedTokens = 0;
                    end = consume;
                    tokens = 0;
                    break;
                }
                tokens += next;
                end++;
            }
            if (consume >= size) {
                break;
            }
            if (end == consume) {
                continue;
            }
            if (end == size) {
                addChunk(chunks, text, units, chunkStart, size, tokenCounter, maxTokens);
                break;
            }
            int split = chooseBoundary(consume, end, distances, peaks);
            boolean forced = split == end || !hasPeak(consume, end, peaks);
            if (split <= consume) {
                split = end;
            }
            int chunkEnd = Math.max(split, consume + 1);
            addChunk(chunks, text, units, chunkStart, chunkEnd, tokenCounter, maxTokens);
            int nextConsume = chunkEnd;
            int nextStart = nextConsume;
            if (forced && overlapMax > 0 && chunks.size() > 0) {
                int overlapUnits = 0;
                int overlapTokens = 0;
                for (int index = chunkEnd - 1; index > consume && overlapUnits < 2; index--) {
                    int candidate = unitTokens.get(index);
                    if (overlapTokens + candidate > overlapMax) {
                        break;
                    }
                    overlapTokens += candidate;
                    overlapUnits++;
                    nextStart = index;
                }
                if (nextStart >= nextConsume || nextStart <= consume) {
                    nextStart = nextConsume;
                    overlapTokens = 0;
                }
                carriedTokens = overlapTokens;
            }
            consume = nextConsume;
            chunkStart = nextStart;
        }
        return chunks;
    }

    private static boolean hasPeak(int from, int to, boolean[] peaks) {
        for (int index = Math.max(1, from + 1); index < Math.min(peaks.length, to); index++) {
            if (peaks[index - 1]) {
                return true;
            }
        }
        return false;
    }

    private int chooseBoundary(int consume, int end, List<Double> distances, boolean[] peaks) {
        int bestForced = end;
        int bestPeak = -1;
        double bestPeakScore = Double.NEGATIVE_INFINITY;
        for (int boundary = consume + 1; boundary <= end; boundary++) {
            int distanceIndex = boundary - 1;
            if (distanceIndex < 0 || distanceIndex >= distances.size()) {
                continue;
            }
            if (peaks[distanceIndex]) {
                double score = distances.get(distanceIndex) == null ? 0 : distances.get(distanceIndex);
                if (score > bestPeakScore) {
                    bestPeakScore = score;
                    bestPeak = boundary;
                }
            }
        }
        if (bestPeak > consume) {
            return bestPeak;
        }
        return bestForced;
    }

    private void addChunk(List<String> chunks, String text, List<Unit> units, int from, int to,
                          ToIntFunction<String> tokenCounter, int maxTokens) {
        if (from >= to) {
            return;
        }
        String content = text.substring(units.get(from).start(), units.get(to - 1).end()).strip();
        if (content.isEmpty()) {
            return;
        }
        if (tokenCounter.applyAsInt(content) <= maxTokens) {
            chunks.add(content);
            return;
        }
        chunks.addAll(splitOversizeUnit(content, maxTokens, tokenCounter));
    }

    private List<String> splitOversizeUnit(String unit, int maxTokens, ToIntFunction<String> tokenCounter) {
        List<String> chunks = new ArrayList<>();
        if (unit.isEmpty()) {
            return chunks;
        }
        if (tokenCounter.applyAsInt(unit) <= maxTokens) {
            chunks.add(unit);
            return chunks;
        }
        int start = 0;
        while (start < unit.length()) {
            int end = findFittingEnd(unit, start, maxTokens, tokenCounter);
            if (end <= start) {
                end = Math.min(unit.length(), start + 1);
            }
            if (end < unit.length()) {
                end = preferClauseBoundary(unit, start, end);
            }
            String piece = unit.substring(start, end).strip();
            if (!piece.isEmpty()) {
                chunks.add(piece);
            }
            start = end;
            while (start < unit.length() && Character.isWhitespace(unit.charAt(start))) {
                start++;
            }
        }
        return chunks;
    }

    private int findFittingEnd(String text, int start, int maxTokens, ToIntFunction<String> tokenCounter) {
        int low = start + 1;
        int high = text.length();
        int best = start;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            String candidate = text.substring(start, middle).strip();
            if (candidate.isEmpty() || tokenCounter.applyAsInt(candidate) <= maxTokens) {
                best = middle;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return best;
    }

    private int preferClauseBoundary(String text, int start, int end) {
        for (int index = end - 1; index > start + Math.max(1, (end - start) / 4); index--) {
            char value = text.charAt(index);
            if ("，,、：:；;".indexOf(value) >= 0) {
                return index + 1;
            }
        }
        return end;
    }

    /**
     * 构造连续覆盖原文的句子单元，处理中文标点、英文句号、小数、日期、引号和换行。
     */
    private List<Unit> sentenceUnits(String text) {
        List<Unit> units = new ArrayList<>();
        int length = text.length();
        int start = 0;
        int index = 0;
        while (index < length) {
            char value = text.charAt(index);
            if (value == '\n') {
                addUnit(units, start, index + 1);
                start = index + 1;
                index++;
                continue;
            }
            if (isSentenceEnd(text, index)) {
                int end = index + 1;
                while (end < length && isSentenceEnd(text, end)) {
                    end++;
                }
                while (end < length && isClosingQuote(text.charAt(end))) {
                    end++;
                }
                addUnit(units, start, end);
                start = end;
                index = end;
                continue;
            }
            index++;
        }
        if (start < length) {
            addUnit(units, start, length);
        }
        return units;
    }

    private static void addUnit(List<Unit> units, int start, int end) {
        if (end > start) {
            units.add(new Unit(start, end));
        }
    }

    private static boolean isSentenceEnd(String text, int index) {
        char value = text.charAt(index);
        if ("。！？!?；;".indexOf(value) >= 0) {
            return true;
        }
        if (value != '.') {
            return false;
        }
        char previous = index > 0 ? text.charAt(index - 1) : 0;
        char next = index + 1 < text.length() ? text.charAt(index + 1) : 0;
        // 小数、版本号、日期中的点不切断。
        if (Character.isDigit(previous) && Character.isDigit(next)) {
            return false;
        }
        if (Character.isLetterOrDigit(previous) && Character.isLetterOrDigit(next)) {
            return false;
        }
        if (next == 0 || Character.isWhitespace(next)) {
            return true;
        }
        return Character.UnicodeScript.of(next) == Character.UnicodeScript.HAN;
    }

    private static boolean isClosingQuote(char value) {
        return "”’」』）)]】》\"'".indexOf(value) >= 0;
    }

    private record Unit(int start, int end) {
        String text(String source) {
            return source.substring(start, end);
        }
    }
}
