-- ============================================================================
-- SmileOS: password history (HIPAA password management)
--
-- Remembers each user's previous 5 passwords, as BCrypt hashes only (never the
-- password itself), so a password change can't go back to a recent one.
-- The backend keeps at most 5 rows per user and works without this table
-- (the reuse check is then skipped and a warning is logged).
--
-- Safe to run more than once.
-- ============================================================================

create table if not exists public.app_user_password_history (
  id bigserial primary key,
  user_id uuid not null references public.app_users(id) on delete cascade,
  password_hash text not null,
  created_at timestamp with time zone not null default now()
);

create index if not exists app_user_password_history_user_idx
  on public.app_user_password_history (user_id, created_at desc);

-- Only the backend reads this table: no access through Supabase's public API.
alter table public.app_user_password_history enable row level security;
