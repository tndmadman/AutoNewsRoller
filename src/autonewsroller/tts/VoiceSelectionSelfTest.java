package autonewsroller.tts;
import autonewsroller.config.NewsConfig;
import java.util.Map;
public final class VoiceSelectionSelfTest {
    public static void main(String[] args){
        NewsConfig base=new NewsConfig();base.set("narrationEngine","auto");
        var v=VoiceSelection.from(Map.of("engine","qwen-design","voice","invisible-sun"));
        var job=v.apply(base);
        if(!"qwen-design".equals(job.get("narrationEngine",""))||!"auto".equals(base.get("narrationEngine","")))throw new AssertionError("Config isolation");
        try{VoiceSelection.from(Map.of("engine","kokoro","voice","af_nicole"));throw new AssertionError("Invalid voice accepted");}
        catch(IllegalArgumentException expected){}
        var masked=VoiceSelection.from(Map.of("engine","auto","voice","auto","effect","masked","intensity",75));
        if(!masked.effectsEnabled()||!masked.equals(VoiceSelection.from(masked.toMap())))throw new AssertionError("Effect setting round trip");
        if(!"masked".equals(masked.apply(base).get("narrationEffect","none")))throw new AssertionError("Effect config");
        try{VoiceSelection.from(Map.of("effect","masked","intensity",101));throw new AssertionError("Invalid intensity accepted");}
        catch(IllegalArgumentException expected){}
        var themed=VoiceSelection.from(Map.of("theme","dystopian-investigative"));
        if(!themed.equals(VoiceSelection.from(themed.toMap())))throw new AssertionError("Theme round trip");
        if(!"dystopian-investigative".equals(themed.apply(base).get("narrationTheme","")))throw new AssertionError("Theme config");
        if(!"default-news".equals(v.theme()))throw new AssertionError("Legacy default theme");
        try{VoiceSelection.from(Map.of("theme","unknown"));throw new AssertionError("Invalid theme accepted");}
        catch(IllegalArgumentException expected){}
        var defaultTheme=autonewsroller.script.NarrationTheme.DEFAULT_NEWS;
        var investigative=autonewsroller.script.NarrationTheme.DYSTOPIAN_INVESTIGATIVE;
        if(!"original".equals(defaultTheme.apply("original",false))||!defaultTheme.fingerprint().isEmpty())throw new AssertionError("Default prompt compatibility");
        if(!investigative.apply("original",false).startsWith("original")||investigative.fingerprint().isEmpty()||
           !investigative.apply("original",true).contains("final payoff"))throw new AssertionError("Theme prompt and cache key");
        System.out.println("VoiceSelectionSelfTest passed");
    }
}
