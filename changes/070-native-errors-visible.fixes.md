Native install: a step that fails while its output goes only to the install log (the database step, for one) now shows
the failure on screen with the end of the log. A stopped PostgreSQL is named before the database step, with the
command that starts it. During database password changes, the installer requests short PostgreSQL errors to keep
the SQL statement out of the displayed log.
