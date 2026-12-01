package app.lianxu.independent

import android.database.sqlite.SQLiteDatabase
import java.io.ByteArrayOutputStream

/** Keep each cursor row small, including when SQLite stores an entire graph as one TEXT. */
internal fun preferenceText(db:SQLiteDatabase,key:String):String? {
    val sql="""WITH RECURSIVE parts(pos,size) AS (
        SELECT 1,length(CAST(value AS BLOB)) FROM preferences WHERE key=?
        UNION ALL SELECT pos+131072,size FROM parts WHERE pos+131072<=size)
        SELECT substr(CAST(p.value AS BLOB),pos,131072) FROM parts JOIN preferences p ON p.key=? ORDER BY pos"""
    return db.rawQuery(sql,arrayOf(key,key)).use{c->
        if(!c.moveToFirst())null else ByteArrayOutputStream().apply{
            do{if(!c.isNull(0))write(c.getBlob(0))}while(c.moveToNext())
        }.toString("UTF-8")
    }
}
