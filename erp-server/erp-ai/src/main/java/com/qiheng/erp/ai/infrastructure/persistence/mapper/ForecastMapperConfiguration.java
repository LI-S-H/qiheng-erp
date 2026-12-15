package com.qiheng.erp.ai.infrastructure.persistence.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

/** 注册预测任务 mapper；主程序原有扫描范围仅覆盖 mapper 包。 */
@Configuration
@MapperScan(basePackageClasses = ForecastTaskMapper.class, annotationClass = Mapper.class)
public class ForecastMapperConfiguration {}
