package com.qiheng.erp.search;

import co.elastic.clients.elasticsearch._types.query_dsl.Query;

import java.util.Collection;
import java.util.Optional;

/**
 * 独立传递的授权范围。
 *
 * <p>必须由服务端可信权限上下文构造；未授权、空模块集合对应 {@link #denyAll()}，
 * 查询直接返回正常空结果，绝不省略过滤。授权过滤由 {@link SearchService} 放在最外层
 * bool.filter，业务查询条件无法覆盖或绕过。</p>
 */
public final class SearchScope {

    private final Query permissionFilter;
    private final boolean denied;
    private final boolean unrestricted;

    private SearchScope(Query permissionFilter, boolean denied, boolean unrestricted) {
        this.permissionFilter = permissionFilter;
        this.denied = denied;
        this.unrestricted = unrestricted;
    }

    /**
     * 用官方 Query 描述授权范围。
     *
     * @param permissionFilter 非空授权过滤条件
     * @return 授权范围
     */
    public static SearchScope of(Query permissionFilter) {
        if (permissionFilter == null) {
            throw new IllegalArgumentException("授权过滤条件不能为空");
        }
        return new SearchScope(permissionFilter, false, false);
    }

    /**
     * 按模块授权字段构造范围；空模块集合明确拒绝，不生成全量查询。
     *
     * @param field          模块授权字段
     * @param allowedModules 授权模块集合
     * @param admin          是否超管
     * @return 授权范围
     */
    public static SearchScope forModules(String field, Collection<String> allowedModules, boolean admin) {
        if (admin) {
            return unrestricted();
        }
        if (allowedModules == null || allowedModules.isEmpty()) {
            return denyAll();
        }
        return of(SearchFilters.in(field, allowedModules));
    }

    /** 超管或明确允许查询全部文档（不是空授权）。 */
    public static SearchScope unrestricted() {
        return new SearchScope(null, false, true);
    }

    /** 无任何授权，固定返回空结果。 */
    public static SearchScope denyAll() {
        return new SearchScope(null, true, false);
    }

    public boolean isDenied() {
        return denied;
    }

    public boolean isUnrestricted() {
        return unrestricted;
    }

    /** 授权过滤条件；无限制或拒绝时为空。 */
    public Optional<Query> permissionFilter() {
        return Optional.ofNullable(permissionFilter);
    }
}
