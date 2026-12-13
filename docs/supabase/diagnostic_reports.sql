-- The table behind Settings → Diagnostics → Send to developer (DiagnosticsReporter), in the fork's
-- Supabase project myonjgeyvpugwqkegsom. Kept here so the policy can be reviewed with the code; it
-- is applied in the Supabase project, not by the app.
create table public.diagnostic_reports (
  id uuid primary key default gen_random_uuid(),
  created_at timestamptz not null default now(),
  kind text not null check (kind in ('manual', 'crash', 'error')),
  install_id uuid not null,
  app_version text not null check (char_length(app_version) <= 64),
  build_type text not null check (char_length(build_type) <= 32),
  device_model text not null check (char_length(device_model) <= 128),
  android_version text not null check (char_length(android_version) <= 64),
  body text not null check (char_length(body) <= 65536)
);

alter table public.diagnostic_reports enable row level security;

-- The app's publishable key (role anon) may only add reports, stamped with the server's own time.
-- No select, update or delete policy exists, so reports cannot be read back or changed with it.
create policy "app can add reports" on public.diagnostic_reports
  for insert to anon
  with check (created_at > now() - interval '5 minutes' and created_at < now() + interval '5 minutes');
