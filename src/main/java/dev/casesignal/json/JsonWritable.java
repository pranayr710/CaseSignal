package dev.casesignal.json;

/** A value that renders itself as a JSON-compatible structure (Map, List, String, Number...). */
public interface JsonWritable {
    Object toJson();
}
