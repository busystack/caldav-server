-- Preserve historical migration checksums, UUIDs, memberships and binding hooks.
ALTER TABLE public.collection_members DROP CONSTRAINT collection_members_permission_check;
ALTER TABLE public.collection_members ADD CONSTRAINT collection_members_permission_check
    CHECK (permission IN ('FREE_BUSY', 'READ', 'WRITE'));
ALTER TABLE public.collection_group_members DROP CONSTRAINT collection_group_members_permission_check;
ALTER TABLE public.collection_group_members ADD CONSTRAINT collection_group_members_permission_check
    CHECK (permission IN ('FREE_BUSY', 'READ', 'WRITE'));

CREATE OR REPLACE VIEW public.collection_effective_members AS
SELECT collection_id, account_id,
    CASE WHEN bool_or(permission = 'WRITE') THEN 'WRITE'
         WHEN bool_or(permission = 'READ') THEN 'READ'
         ELSE 'FREE_BUSY' END AS permission
FROM (
    SELECT collection_id, account_id, permission FROM public.collection_members
    UNION ALL
    SELECT grant_row.collection_id, membership.account_id, grant_row.permission
    FROM public.collection_group_members grant_row
    JOIN public.sharing_group_members membership ON membership.group_id = grant_row.group_id
) grants
GROUP BY collection_id, account_id;
