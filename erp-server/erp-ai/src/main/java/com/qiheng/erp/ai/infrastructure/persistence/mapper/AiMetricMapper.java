package com.qiheng.erp.ai.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiMetric;
import com.qiheng.erp.ai.infrastructure.persistence.handler.JsonMetricDependencyListTypeHandler;
import com.qiheng.erp.common.handler.JsonStringListTypeHandler;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

/**
 * ai_metric 数据访问。
 *
 * <p>同步和权限核验需要看到 deleted=1 的记录，因此加载方法使用显式列清单的自定义 SQL，
 * 不使用自动追加逻辑删除条件的通用查询。</p>
 */
public interface AiMetricMapper extends BaseMapper<AiMetric> {

    String COLUMNS = "id, name, aliases, keywords, description, formula, dependencies, requirements, "
            + "unit, module_code, status, version, deleted, create_time, update_time";

    @Select("SELECT " + COLUMNS + " FROM ai_metric WHERE id = #{id}")
    @Results(id = "aiMetricResult", value = {
            @Result(column = "id", property = "id", id = true),
            @Result(column = "aliases", property = "aliases", typeHandler = JsonStringListTypeHandler.class),
            @Result(column = "keywords", property = "keywords", typeHandler = JsonStringListTypeHandler.class),
            @Result(column = "dependencies", property = "dependencies",
                    typeHandler = JsonMetricDependencyListTypeHandler.class),
            @Result(column = "requirements", property = "requirements", typeHandler = JsonStringListTypeHandler.class)
    })
    AiMetric selectAnyById(@Param("id") Long id);

    @Select("""
            <script>
            SELECT id, name, aliases, keywords, description, formula, dependencies, requirements,
                   unit, module_code, status, version, deleted, create_time, update_time
            FROM ai_metric
            WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY id
            </script>
            """)
    @ResultMap("aiMetricResult")
    List<AiMetric> selectAnyByIds(@Param("ids") Collection<Long> ids);

    @Select("""
            SELECT id, name, aliases, keywords, description, formula, dependencies, requirements,
                   unit, module_code, status, version, deleted, create_time, update_time
            FROM ai_metric
            WHERE deleted = 0
            ORDER BY id
            """)
    @ResultMap("aiMetricResult")
    List<AiMetric> selectAllNotDeleted();

    /** 授权范围内的启用指标名称，用于小模型提示，不返回公式和全库元数据。 */
    @Select("""
            SELECT id, name FROM ai_metric
            WHERE deleted = 0 AND status = 1
            ORDER BY id LIMIT #{limit}
            """)
    List<AiMetric> selectEnabledNamesAll(@Param("limit") int limit);

    @Select("""
            <script>
            SELECT id, name FROM ai_metric
            WHERE deleted = 0 AND status = 1
              AND module_code IN
              <foreach collection="modules" item="module" open="(" separator="," close=")">#{module}</foreach>
            ORDER BY id LIMIT #{limit}
            </script>
            """)
    List<AiMetric> selectEnabledNamesByModules(@Param("modules") Collection<String> modules,
                                               @Param("limit") int limit);

    /** 读取授权范围内全部启用名称（仅 id、name），由业务层在内存中按问题优先级选择提示。 */
    @Select("""
            SELECT id, name FROM ai_metric
            WHERE deleted = 0 AND status = 1
            ORDER BY id
            """)
    List<AiMetric> selectEnabledNameHintsAll();

    @Select("""
            <script>
            SELECT id, name FROM ai_metric
            WHERE deleted = 0 AND status = 1
              AND module_code IN
              <foreach collection="modules" item="module" open="(" separator="," close=")">#{module}</foreach>
            ORDER BY id
            </script>
            """)
    List<AiMetric> selectEnabledNameHintsByModules(@Param("modules") Collection<String> modules);
}
