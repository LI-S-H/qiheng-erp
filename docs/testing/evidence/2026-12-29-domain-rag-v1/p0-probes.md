# P0 基线探针记录

- 分支/HEAD：main / 3f1dbe881d01ff204bc2d29044ee9d82c6f3bce4；完整状态见 p0-git-state.txt。
- 运行环境：JDK 21.0.9，Maven 3.9.4；项目实际依赖 Spring AI 1.1.2、SAA 1.1.2.0、Extensions 1.1.2.1。
- ES：本机 9200 可用（需认证），已安装 analysis-ik 插件；隔离物理索引 mapping 的 dense_vector 1024/cosine 与 IK 在 P2 真实 IT 中验证。
- Ollama：本机 11434 可用；`/api/show` 显示 `qwen3.5:2b-erp-10k` 参数 `num_ctx=10240`、`temperature=1`（调用时覆盖为 0），`qwen3-embedding:0.6b` 可用。
- 分句器探针：SAA `SentenceSplitter` 使用 OpenNLP 英文句段模型，对中文句号/感叹号与空行处理不可靠；SAA `RecursiveCharacterTextSplitter` 按长度切分并丢失空行边界；Spring AI `TokenTextSplitter` 也不保证中文标点与空行保真。因此领域模块实现独立的中文标点/小数/日期/空行保真分句与固定窗口语义切分，并保留测试。
- 工具状态写回探针：SAA 提供 `ToolContextHelper.getStateForUpdate(toolContext)`，工具可取得框架维护的状态增量 Map；`StateSerializeProbeTest` 已验证 BEFORE_AGENT 写入 `OverAllState` 后经序列化和检查点恢复保留 Map。P5/P6 将用真实工具写回验证同轮下一模型与 Redis 恢复。
