---
outline: deep
aside: false
---

# About

**sqiffy** _(or just squiffy 🍹)_ - Experimental compound **SQ**L framework with type-safe DSL API generated at compile-time from scheme d**iff**.
It is dedicated for applications, plugins & libraries responsible for internal database management.

### Supported databases

| Database                                                                                                       | Support          | Notes                                                                                                                                                                                                                                                                                                             |
|----------------------------------------------------------------------------------------------------------------|------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| [PostgreSQL](https://www.postgresql.org/), [Embedded PostgreSQL](https://github.com/zonkyio/embedded-postgres) | Full support     | Main target of the library.                                                                                                                                                                                                                                                                                       |
| [MariaDB](https://mariadb.org/), [MySQL](https://www.mysql.com/)                                               | Supported        | All operations should be supported, but some of the features might not be available.                                                                                                                                                                                                                              |
| [SQLite](https://www.sqlite.org/index.html)                                                                    | Work in progress | Use Xerial SQLite JDBC. Review [SQLite storage and upgrade requirements](../dsl/dialects.md#sqlite) before opening an existing file. |
| [H2 (MySQL mode)](http://www.h2database.com/html/features.html#compatibility)                                  | Unstable         | Such as SQLite, H2 implements SQL standard on their own & some of the compatibility features are just a fake mocks. In most cases, it's just better to use other databases (or their embedded variants).                                                                                                          |

