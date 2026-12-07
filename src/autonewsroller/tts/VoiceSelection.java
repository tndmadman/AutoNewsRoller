package autonewsroller.tts;

import autonewsroller.config.NewsConfig;
import java.util.*;

/** Validated claim-scoped narration settings. Auto preserves existing defaults. */
public record VoiceSelection(String engine,String voice) {
    private static final Map<String,List<String>> OPTIONS=Map.of(
        "auto",List.of("auto"),
        "kokoro",List.of("af_sarah","am_michael","af_heart","af_bella","am_adam"),
        "qwen-custom",List.of("Ryan","Aiden","Vivian","Serena"),
        "qwen-design",List.of("invisible-sun"));
    public static boolean validProfileId(String id){return id!=null&&id.matches("[a-z0-9][a-z0-9-]{0,35}-[a-f0-9]{12}");}
    public VoiceSelection {
        if(engine==null||voice==null||!("qwen-clone".equals(engine)?validProfileId(voice):OPTIONS.getOrDefault(engine,List.of()).contains(voice)))
            throw new IllegalArgumentException("Unsupported narration engine or voice");
    }
    public static VoiceSelection from(Map<String,Object> settings){
        return new VoiceSelection(String.valueOf(settings.getOrDefault("engine","auto")),
            String.valueOf(settings.getOrDefault("voice","auto")));
    }
    public Map<String,Object> toMap(){return Map.of("engine",engine,"voice",voice);}
    public static Map<String,List<String>> options(){return OPTIONS;}
    public static Map<String,List<String>> options(Collection<String> profiles){
        var result=new LinkedHashMap<>(OPTIONS);
        result.put("qwen-clone",profiles.stream().filter(VoiceSelection::validProfileId).distinct().sorted().limit(256).toList());
        return result;
    }
    public NewsConfig apply(NewsConfig base){
        NewsConfig job=base.copy();
        job.set("narrationEngine",engine);job.set("narrationVoice",voice);
        return job;
    }
}
