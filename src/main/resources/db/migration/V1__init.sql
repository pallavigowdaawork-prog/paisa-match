create table run (
    id bigserial primary key,
    fingerprint char(64) not null unique,
    label text not null,
    created_at timestamptz not null default now()
);

create table comparison (
    run_id bigint not null references run (id),
    position smallint not null,
    name text not null,
    left_total bigint not null,
    right_total bigint not null,
    difference bigint not null,
    explained bigint not null,
    primary key (run_id, position),
    check (difference = left_total - right_total and difference = explained)
);

create table exception_item (
    id bigserial primary key,
    run_id bigint not null references run (id),
    kind text not null,
    amount bigint not null check (amount >= 0),
    refs text[] not null,
    explanation text not null,
    payments_diff bigint not null,
    bank_diff bigint not null,
    fee_diff bigint not null,
    resolved_by text,
    resolved_at timestamptz,
    resolution_note text,
    check ((resolved_at is null) = (resolved_by is null) and (resolved_at is null) = (resolution_note is null))
);

create index exception_item_run on exception_item (run_id);

create table resolution_log (
    id bigserial primary key,
    exception_id bigint not null references exception_item (id),
    action text not null check (action in ('resolved', 'reopened')),
    by_name text not null,
    note text,
    at timestamptz not null default now()
);
