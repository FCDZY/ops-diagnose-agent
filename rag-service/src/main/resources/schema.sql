-- ==========================================================================
-- rag-service 知识库表结构（MySQL / H2-MySQL模式 通用）
--
-- 由 Spring Boot 的 spring.sql.init 在启动时自动执行（mode=always）。
-- 建表语句刻意只用最基础的语法，保证在 MySQL 8 和 H2 的 MODE=MySQL 下都能跑，
-- 这样默认配置连 MySQL、演示配置连 H2，同一份脚本通吃。
--
-- 为什么用 VARCHAR 而不是 TEXT？
-- TEXT 在 H2 里是 CLOB，LIKE 的行为和 MySQL 不完全一致；
-- 而知识文档本来就该有长度上限（太长说明该拆文档了），VARCHAR 更严格也更安全。
-- ==========================================================================

CREATE TABLE IF NOT EXISTS ops_knowledge
(
    id       BIGINT        NOT NULL COMMENT '主键',
    title    VARCHAR(200)  NOT NULL COMMENT '故障标题',
    category VARCHAR(50)   NOT NULL COMMENT '分类：数据库/缓存/应用/JVM',
    keywords VARCHAR(500)  NOT NULL COMMENT '检索关键词，逗号分隔（打分时权重较高）',
    symptom  VARCHAR(1000) NOT NULL COMMENT '故障现象：监控和日志上能看到什么',
    cause    VARCHAR(1000) NOT NULL COMMENT '根因分析',
    solution VARCHAR(1500) NOT NULL COMMENT '解决方案与处置步骤',
    PRIMARY KEY (id)
);

-- 演示用：每次启动重置知识库，保证多次启动不会插入重复数据（幂等）。
-- 生产环境不要这么干，应该用 Flyway / Liquibase 做版本化迁移，
-- 知识文档的增删改也应该走后台管理页面而不是 SQL 脚本。
DELETE FROM ops_knowledge;
