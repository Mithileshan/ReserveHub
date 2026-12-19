create table roles(name varchar(20) primary key);
insert into roles values('ADMIN'),('USER');
create table accounts(id uuid primary key,name varchar(64) not null unique,password_hash text not null,role varchar(20) not null references roles,created timestamptz default now());
create table resources(id uuid primary key default gen_random_uuid(),name text not null,capacity int not null check(capacity between 1 and 1000),active boolean not null default true,revision bigint not null default 0,unique(id,capacity));
create table slots(id uuid primary key default gen_random_uuid(),resource uuid not null,starts timestamptz not null,ends timestamptz not null,capacity int not null,reserved int not null default 0,
 foreign key(resource,capacity) references resources(id,capacity) on update cascade,
 unique(id,capacity),unique(resource,starts),check(starts<ends),check(reserved between 0 and capacity));
create table reservations(id uuid primary key default gen_random_uuid(),owner uuid not null references accounts,slot uuid not null,capacity int not null,status text not null check(status in ('HELD','CONFIRMED','CANCELLED','EXPIRED')),expires timestamptz,created timestamptz default clock_timestamp(),
 foreign key(slot,capacity) references slots(id,capacity) on update cascade,check(status!='HELD' or expires is not null));
create unique index exclusive_slot on reservations(slot) where capacity=1 and status in ('CONFIRMED','HELD');
create unique index one_per_user on reservations(owner,slot) where status in ('CONFIRMED','HELD');
create index owner_history on reservations(owner,created desc);
create index expiry on reservations(expires) where status='HELD';
create table request_keys(owner uuid references accounts,token text,reservation uuid not null unique references reservations,hold boolean not null,primary key(owner,token));
create table history(id bigserial primary key,reservation uuid references reservations,status text not null,changed timestamptz default clock_timestamp());
create index transitions on history(reservation,id);
create table audit(id bigserial primary key,actor uuid references accounts,subject uuid not null,action text not null,correlation text,created timestamptz default clock_timestamp());
