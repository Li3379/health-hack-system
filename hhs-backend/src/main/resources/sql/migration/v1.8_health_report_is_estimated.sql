-- =====================================================
-- HHS 健康报告补齐缺失列：health_report.is_estimated
-- 文件: hhs-backend/src/main/resources/sql/migration/v1.8_health_report_is_estimated.sql
-- 日期: 2026-12-18
-- =====================================================
--
-- 【背景】
--   生成健康报告接口（GET /api/health/report、POST /api/health/report/generate）
--   在生产环境稳定报错「服务暂时不可用，请稍后重试」。根因经生产日志确认：
--
--     BadSqlGrammarException
--     ### Cause: java.sql.SQLSyntaxErrorException:
--         Unknown column 'is_estimated' in 'field list'
--     ### SQL: INSERT INTO health_report ( ..., user_info, is_estimated,
--                generated_at, created_at ) VALUES ( ... )
--
--   `HealthReport` 实体自 commit 17f41ce（修评分持久化）起就包含 is_estimated，
--   但该列当年只写进了「建库脚本 schema.sql 的 CREATE TABLE」，**没有配套的
--   ALTER 迁移**。`CREATE TABLE IF NOT EXISTS` 对已存在的老库是空操作，因此：
--     - 全新装库：有这一列，功能正常；
--     - 存量库（生产即为存量库，health_report 里还留着 2026-03 / 2026-05 的旧报告）：
--       永远不会补这一列 → 报告生成/读取全链路 SQL 报未知列 → 500。
--
-- 【本脚本做一件事】
--   给 health_report 补上 is_estimated 列，定义与 schema.sql 完全一致：
--     TINYINT(1) NOT NULL DEFAULT 0，位置 AFTER user_info。
--   存量行自动取默认值 0（= 非预估数据），语义正确：旧报告都是 AI/正常生成
--   流程写入的，从未走过 fallback 兜底。
--
-- 【幂等性】
--   MySQL 8.0 不支持 ADD COLUMN IF NOT EXISTS，故沿用 v1.4 的
--   information_schema 判定 + 预处理语句实现幂等，重复执行安全。
--
-- 【执行顺序】
--   本脚本只做加法，不改任何既有列，新旧代码都能跑。可先于或晚于发版执行。
-- =====================================================

USE hhs;

SET @col_exists := (
    SELECT COUNT(*)
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'health_report'
      AND COLUMN_NAME = 'is_estimated'
);

SET @ddl := IF(
    @col_exists = 0,
    'ALTER TABLE `health_report`
       ADD COLUMN `is_estimated` TINYINT(1) NOT NULL DEFAULT 0
         COMMENT ''Whether report uses estimated data (1=yes, 0=no)''
         AFTER `user_info`',
    'SELECT ''is_estimated already exists, skipped'' AS note'
);
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 校验
SELECT
    COLUMN_NAME,
    COLUMN_TYPE,
    IS_NULLABLE,
    COLUMN_DEFAULT
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME = 'health_report'
  AND COLUMN_NAME = 'is_estimated';
