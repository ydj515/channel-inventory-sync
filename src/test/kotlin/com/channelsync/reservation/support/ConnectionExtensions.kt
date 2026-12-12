package com.channelsync.reservation.support

import java.sql.Connection

/** Executes one statement on this connection and returns the update count. */
fun Connection.executeUpdate(sql: String): Int = createStatement().use { it.executeUpdate(sql) }

/** Returns the first column of the single row [sql] yields, as text. */
fun Connection.queryForString(sql: String): String =
    createStatement().use { statement ->
        statement.executeQuery(sql).use { resultSet ->
            check(resultSet.next()) { "Query returned no row: $sql" }
            resultSet.getString(1)
        }
    }
