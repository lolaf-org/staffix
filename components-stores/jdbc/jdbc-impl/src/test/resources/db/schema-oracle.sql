
    drop table fix_components cascade constraints;

    create table fix_components (
        engine_id varchar2(255 char) not null,
        store_instance_id varchar2(255 char) not null,
        component varchar2(255 char) not null,
        settings clob not null,
        updated_at timestamp(9) with time zone not null,
        version number(19,0) not null,
        primary key (engine_id, store_instance_id, component)
    );
