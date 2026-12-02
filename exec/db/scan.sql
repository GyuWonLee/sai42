-- 개인정보·비밀값 잔존 검사: public 스키마의 모든 text/jsonb/varchar 컬럼에서 패턴이 남은 행 수를 센다.
-- 0건 컬럼은 출력하지 않고, 값 자체도 출력하지 않는다.
CREATE TEMP TABLE scan_pattern(kind text, pat text, excl text);
INSERT INTO scan_pattern VALUES
  ('email',  '[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+\.[A-Za-z0-9.-]*[A-Za-z]{2,}', '@example\.test'),
  ('mobile', '01[016789][- .]?[0-9]{3,4}[- .]?[0-9]{4}', NULL),
  ('secret', 'serviceKey=[A-Za-z0-9%]{10,}|Bearer [A-Za-z0-9._-]{16,}|sk-[A-Za-z0-9_-]{20,}|AKIA[0-9A-Z]{16}|\$2[aby]\$[0-9]{2}\$', NULL);
CREATE TEMP TABLE scan_result(kind text, tbl text, col text, hits bigint);
DO $$
DECLARE r record; p record; n bigint;
BEGIN
  FOR r IN SELECT c.table_name t, c.column_name col
             FROM information_schema.columns c JOIN information_schema.tables tb
               ON tb.table_schema = c.table_schema AND tb.table_name = c.table_name AND tb.table_type = 'BASE TABLE'
            WHERE c.table_schema = 'public' AND c.data_type IN ('text','jsonb','character varying') LOOP
    FOR p IN SELECT * FROM scan_pattern LOOP
      IF p.excl IS NULL THEN
        EXECUTE format('SELECT count(*) FROM %I WHERE %I::text ~ %L', r.t, r.col, p.pat) INTO n;
      ELSE
        EXECUTE format('SELECT count(*) FROM %I WHERE regexp_replace(%I::text, %L, '''', ''g'') ~ %L',
                       r.t, r.col, '[A-Za-z0-9._%+-]+' || p.excl, p.pat) INTO n;
      END IF;
      IF n > 0 THEN INSERT INTO scan_result VALUES (p.kind, r.t, r.col, n); END IF;
    END LOOP;
  END LOOP;
END $$;
SELECT kind, tbl, col, hits FROM scan_result ORDER BY kind, hits DESC;
