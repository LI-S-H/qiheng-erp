package com.qiheng.erp.search.domain;

import org.springframework.ai.embedding.EmbeddingModel;

import java.util.ArrayList;
import java.util.List;

/**
 * 对 Spring AI EmbeddingModel 做分批、顺序和合法性校验的领域适配。
 */
public final class SpringAiEmbeddingService implements EmbeddingService {

    private final EmbeddingModel model;
    private final String modelName;
    private final int dimensions;
    private final int batchSize;

    public SpringAiEmbeddingService(EmbeddingModel model, String modelName, int dimensions, int batchSize) {
        if (model == null) {
            throw new IllegalArgumentException("EmbeddingModel 不能为空");
        }
        if (modelName == null || modelName.isBlank()) {
            throw new IllegalArgumentException("向量模型标识不能为空");
        }
        if (dimensions < 1) {
            throw new IllegalArgumentException("向量维度必须大于零");
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException("向量批大小必须大于零");
        }
        this.model = model;
        this.modelName = modelName.trim();
        this.dimensions = dimensions;
        this.batchSize = batchSize;
    }

    @Override
    public String model() {
        return modelName;
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        List<String> normalized = new ArrayList<>(texts.size());
        for (String text : texts) {
            if (text == null || text.isBlank()) {
                throw new EmbeddingException("向量输入正文不能为空");
            }
            normalized.add(text);
        }
        List<float[]> vectors = new ArrayList<>(normalized.size());
        for (int from = 0; from < normalized.size(); from += batchSize) {
            List<String> batch = normalized.subList(from, Math.min(normalized.size(), from + batchSize));
            List<float[]> encoded;
            try {
                encoded = model.embed(batch);
            } catch (EmbeddingException error) {
                throw error;
            } catch (RuntimeException error) {
                throw new EmbeddingException("向量服务不可用：" + error.getClass().getSimpleName(), error);
            }
            if (encoded == null || encoded.size() != batch.size()) {
                throw new EmbeddingException("向量返回条数不一致：期望 " + batch.size()
                        + "，实际 " + (encoded == null ? 0 : encoded.size()));
            }
            for (float[] vector : encoded) {
                validate(vector);
                vectors.add(vector);
            }
        }
        return List.copyOf(vectors);
    }

    private void validate(float[] vector) {
        if (vector == null || vector.length != dimensions) {
            throw new EmbeddingException("向量维度不一致，期望 " + dimensions);
        }
        boolean nonZero = false;
        for (float value : vector) {
            if (!Float.isFinite(value)) {
                throw new EmbeddingException("向量包含非有限值");
            }
            if (value != 0.0f) {
                nonZero = true;
            }
        }
        if (!nonZero) {
            throw new EmbeddingException("向量不能全为零");
        }
    }
}
