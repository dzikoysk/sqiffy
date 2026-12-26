--liquibase formatted sql
--changeset sqiffy:failed-rebuild splitStatements:true
PRAGMA legacy_alter_table=ON;
ALTER TABLE "__sqiffy_missing" RENAME TO "missing";
PRAGMA legacy_alter_table=OFF;
