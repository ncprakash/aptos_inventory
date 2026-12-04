-- making idempotency keys to avoid multiple shipping
-- multiple ordering
-- multiple reservation
create table idempotency_keys(
    key text primary key,
    endpoint text not null ,
    request_hash text not null,
    status text not null check(status in ('IN_PROGRESS','DONE')),
    response_code  int,
    response_body text,
    created_at timestamptz not null default now()
);