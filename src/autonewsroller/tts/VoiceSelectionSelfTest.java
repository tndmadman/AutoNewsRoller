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
        System.out.println("VoiceSelectionSelfTest passed");
    }
}
