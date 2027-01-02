-- A recovered account can see the same shares again. Tokens from its previous
-- enabled lifetime must never resume a frozen pre-disable view. Do this on
-- re-enable (offline recovery), without locking collections on the online
-- account-disable path while an in-flight writer is rechecking credentials.
CREATE FUNCTION public.dav_recovered_sync_generation() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    UPDATE public.collections c SET generation = gen_random_uuid()
    WHERE c.owner_id = NEW.id OR c.id IN (
        SELECT m.collection_id FROM public.collection_effective_members m
        WHERE m.account_id = NEW.id AND m.permission <> 'FREE_BUSY'
    );
    RETURN NEW;
END $$;

CREATE TRIGGER dav_recovered_sync_generation
    AFTER UPDATE OF enabled ON public.accounts
    FOR EACH ROW WHEN (NEW.enabled AND NOT OLD.enabled)
    EXECUTE FUNCTION public.dav_recovered_sync_generation();
