package com.qiheng.erp.ai.infrastructure.persistence.handler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedJdbcTypes;
import org.apache.ibatis.type.MappedTypes;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/** ai_metric.dependencies 的 JSON 数组类型处理器，每项只允许 name、tables、acquisition。 */
@MappedTypes({List.class})
@MappedJdbcTypes({JdbcType.VARCHAR})
public class JsonMetricDependencyListTypeHandler extends BaseTypeHandler<List<MetricDependency>> {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<MetricDependency>> TYPE = new TypeReference<>() {
    };

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, List<MetricDependency> parameter,
                                    JdbcType jdbcType) throws SQLException {
        try {
            ps.setString(i, MAPPER.writeValueAsString(parameter));
        } catch (JsonProcessingException error) {
            throw new SQLException("指标依赖序列化失败：" + error.getMessage(), error);
        }
    }

    @Override
    public List<MetricDependency> getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return read(rs.getString(columnName));
    }

    @Override
    public List<MetricDependency> getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return read(rs.getString(columnIndex));
    }

    @Override
    public List<MetricDependency> getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return read(cs.getString(columnIndex));
    }

    private List<MetricDependency> read(String json) throws SQLException {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<MetricDependency> result = MAPPER.readValue(json, TYPE);
            return result == null ? List.of() : result;
        } catch (JsonProcessingException error) {
            throw new SQLException("指标依赖反序列化失败：" + error.getMessage(), error);
        }
    }
}
