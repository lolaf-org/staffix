
    set client_min_messages = WARNING;

    drop table if exists fix_components cascade;

    create table fix_components (
        engine_id varchar(255) not null,
        store_instance_id varchar(255) not null,
        component varchar(255) not null,
        settings text not null,
        updated_at timestamp(6) with time zone not null,
        version bigint not null,
        primary key (engine_id, store_instance_id, component)
    );
