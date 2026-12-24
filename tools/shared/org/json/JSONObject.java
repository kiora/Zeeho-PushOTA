package org.json;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** Minimal test-only adapter for flat string/number fixtures. Android uses its own JSONObject. */
public final class JSONObject {
    private static final Pattern FIELD=Pattern.compile("\\s*\"([A-Za-z0-9_]+)\"\\s*:\\s*(?:\"([^\"]*)\"|([0-9]+))\\s*");
    private final Map<String,Object> values=new LinkedHashMap<>();
    public JSONObject() {}
    public JSONObject(String json) {
        if(!json.startsWith("{") || !json.endsWith("}"))throw new IllegalArgumentException(json);
        var body=json.substring(1,json.length()-1).trim();
        if(body.isEmpty())return;
        for(String field:body.split(",")){
            var m=FIELD.matcher(field);
            if(!m.matches())throw new IllegalArgumentException(field);
            put(m.group(1),m.group(2)!=null?m.group(2):Long.valueOf(m.group(3)));
        }
    }
    public JSONObject put(String key,Object value){values.put(key,value);return this;}
    public boolean has(String key){return values.containsKey(key);}
    public String optString(String key){return values.getOrDefault(key,"").toString();}
    @Override public String toString(){
        var out=new java.util.StringJoiner(",","{","}");
        values.forEach((key,value)->out.add("\""+key+"\":"+(value instanceof Number?value:"\""+value+"\"")));
        return out.toString();
    }
}
