-- Put these pg_hba.conf rules before generic rules to confine this login to the portal database:
-- host <portal-database> web_readonly 127.0.0.1/32 scram-sha-256
-- host all               web_readonly all          reject
BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'web_readonly') THEN
        CREATE ROLE web_readonly LOGIN;
    END IF;
END
$$;

ALTER ROLE web_readonly WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS;
ALTER ROLE web_readonly SET default_transaction_read_only = on;

CREATE OR REPLACE VIEW public.v_public_leaderboards WITH (security_barrier = true) AS
WITH scores AS (
    SELECT 'points_current' AS category, subject_uid, current_points::bigint AS value
    FROM public.mdttrustprofiles WHERE current_points > 0
    UNION ALL
    SELECT 'playtime', subject_uid, play_millis / 60000
    FROM public.mdtseniorityprofiles WHERE play_millis >= 60000
    UNION ALL
    SELECT 'achievements', subject_uid, count(*)
    FROM public.mdtplayerachievements GROUP BY subject_uid
    UNION ALL
    SELECT 'forum_posts', subject_uid, total_posts::bigint
    FROM public.mdtforumauthorstats WHERE total_posts > 0
    UNION ALL
    SELECT 'received_likes', subject_uid, received_likes::bigint
    FROM public.mdtreputationstats WHERE received_likes > 0
)
SELECT s.category,
       row_number() OVER (PARTITION BY s.category ORDER BY s.value DESC, s.subject_uid) AS rank,
       CASE WHEN left(n.nickname, 1) ~ '^[[:alpha:]]$' THEN left(n.nickname, 1) || '***'
            ELSE '玩家' END AS display_name,
       s.value
FROM scores AS s
LEFT JOIN public.mdtplayersubjects AS p ON p.subject_uid = s.subject_uid
CROSS JOIN LATERAL (SELECT btrim(regexp_replace(p.last_name, '\[[^][]*\]', '', 'g')) AS nickname) AS n
WHERE s.subject_uid ~ '^account:[1-9][0-9]*$';

REVOKE ALL ON ALL TABLES IN SCHEMA public FROM web_readonly;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM web_readonly;
REVOKE CREATE ON SCHEMA public FROM web_readonly;
REVOKE ALL ON public.v_public_leaderboards FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO web_readonly;
GRANT SELECT ON public.v_public_leaderboards TO web_readonly;

DO $$
BEGIN
    -- TEMP is granted to PUBLIC by default, so a per-role revoke cannot remove it.
    EXECUTE format('REVOKE TEMPORARY ON DATABASE %I FROM PUBLIC, web_readonly', current_database());
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO web_readonly', current_database());
    IF has_schema_privilege('web_readonly', 'public', 'CREATE')
       OR has_database_privilege('web_readonly', current_database(), 'CREATE,TEMPORARY')
       OR EXISTS (SELECT 1 FROM pg_auth_members WHERE member = 'web_readonly'::regrole)
       OR EXISTS (
           SELECT 1 FROM pg_class AS c
           JOIN pg_namespace AS n ON n.oid = c.relnamespace
           WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
             AND c.oid <> 'public.v_public_leaderboards'::regclass
             AND has_table_privilege('web_readonly', c.oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
       ) THEN
        RAISE EXCEPTION 'web_readonly has inherited privileges beyond the public leaderboard view';
    END IF;
END
$$;

COMMIT;
