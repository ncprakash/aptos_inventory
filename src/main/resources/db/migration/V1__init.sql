CREATE TABLE nodes
(
    id   TEXT primary key,
    type    text NOT NULL check(type in ('WAREHOUSE','STORE')),
    name varchar(100) not null,
    lat  double precision not null,
    lon double precision not null
);
create table  skus (
    id TEXT primary key,
    name  varchar(100) not null
);
create table inventory (
    sku_id text,
  node_id text,
    foreign key (sku_id) references skus(id),
    foreign key (node_id) references nodes(id),
  on_hand int not null,
  reserved int not null default 0,
    safety_stock int not null default 0,
     primary key (sku_id,node_id),
    check( reserved>=0 and reserved<= on_hand -safety_stock)
);