package dev.casesignal.ops;

import dev.casesignal.json.Json;
import java.time.Instant;
import java.util.*;
import java.util.logging.*;

/** One JSON object per log line; exception messages and request payloads are omitted. */
public final class JsonLogFormatter extends java.util.logging.Formatter {
    public static void install() {
        for(Handler handler:Logger.getLogger("").getHandlers())handler.setFormatter(new JsonLogFormatter());
    }
    @Override public String format(LogRecord record) {
        Map<String,Object> event=new LinkedHashMap<>();
        event.put("at",Instant.ofEpochMilli(record.getMillis()).toString());event.put("level",record.getLevel().getName());
        String message=formatMessage(record);
        if(message.startsWith("{")) {
            try {event.putAll(Json.parseObject(message));}catch(RuntimeException error){event.put("message","Unparseable structured log");}
        } else event.put("message",message);
        if(record.getThrown()!=null)event.put("exception",record.getThrown().getClass().getName());
        return Json.write(event)+System.lineSeparator();
    }
}
