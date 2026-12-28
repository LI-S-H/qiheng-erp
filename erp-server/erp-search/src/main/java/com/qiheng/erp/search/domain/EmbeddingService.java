package com.qiheng.erp.search.domain;

import java.util.List;

/** 领域知识向量编码能力。 */
public interface EmbeddingService {

    /** 实际使用的向量模型标识，必须与文档索引记录一致。 */
    String model();

    /** 向量维度。 */
    int dimensions();

    /**
     * 按输入顺序批量编码，返回条数、顺序和维度必须严格一致。
     *
     * @param texts 非空文本列表
     * @return 与输入一一对应的有限非零向量
     */
    List<float[]> embed(List<String> texts);
}
