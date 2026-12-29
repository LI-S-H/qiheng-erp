package com.qiheng.erp.search.fusion;

import java.util.Map;
import java.util.Objects;

/** 多路检索排名的加权倒数融合。 */
public final class RrfFusion {
    private RrfFusion() {
    }

    /**
     * 按已请求路径的最大可能得分归一化，未命中的路径仍计入分母。
     *
     * @param k 正的排名平滑常数
     * @param weights 已请求路径及其非负权重
     * @param ranks 当前文档各命中路径的一基排名
     * @return 零到一之间的检索分
     */
    public static double score(int k, Map<String, Double> weights, Map<String, Integer> ranks) {
        Objects.requireNonNull(weights, "weights");
        Objects.requireNonNull(ranks, "ranks");
        if (k <= 0 || weights.isEmpty() || !weights.keySet().containsAll(ranks.keySet())) {
            throw new IllegalArgumentException("无效的融合参数或路径");
        }
        double totalWeight = 0;
        double raw = 0;
        for (var entry : weights.entrySet()) {
            Double weight = entry.getValue();
            if (weight == null || !Double.isFinite(weight) || weight < 0) {
                throw new IllegalArgumentException("路径权重必须为非负有限数");
            }
            totalWeight += weight;
            Integer rank = ranks.get(entry.getKey());
            if (ranks.containsKey(entry.getKey())) {
                if (rank == null || rank < 1) {
                    throw new IllegalArgumentException("排名必须从一开始");
                }
                raw += weight / ((double) k + rank);
            }
        }
        if (!Double.isFinite(totalWeight) || totalWeight <= 0) {
            throw new IllegalArgumentException("路径权重总和必须为正有限数");
        }
        return raw / (totalWeight / ((double) k + 1));
    }
}
