package org.fossify.calendar.interfaces

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import org.fossify.calendar.models.CalendarEntity

@Dao
interface CalendarsDao {
    @Query("SELECT * FROM event_types ORDER BY title ASC")
    fun getCalendars(): List<CalendarEntity>

    @Query("SELECT * FROM event_types WHERE id = :id")
    fun getCalendarWithId(id: Long): CalendarEntity?

    @Query("SELECT id FROM event_types WHERE title = :title COLLATE NOCASE")
    fun getCalendarIdWithTitle(title: String): Long?

    @Query("SELECT EXISTS(SELECT 1 FROM event_types WHERE title = :title COLLATE NOCASE AND id != :except)")
    fun otherCalendarHasTitle(title: String, except: Long): Boolean

    @Query("SELECT * FROM event_types WHERE caldav_calendar_id = :calendarId")
    fun getCalendarWithCalDAVCalendarId(calendarId: Int): CalendarEntity?

    @Query("DELETE FROM event_types WHERE caldav_calendar_id IN (:ids)")
    fun deleteCalendarsWithCalendarIds(ids: List<Int>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertOrUpdate(calendar: CalendarEntity): Long

    @Delete
    fun deleteCalendars(calendars: List<CalendarEntity>)
}
