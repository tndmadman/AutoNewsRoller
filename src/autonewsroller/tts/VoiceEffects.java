package autonewsroller.tts;

import autonewsroller.config.NewsConfig;
import autonewsroller.util.Json;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Identical audio-only postprocessing for production and voice previews. */
public final class VoiceEffects {
    private static final Set<String> EFFECTS=Set.of("none","cinematic","masked","radio","digital","deep");
    public static final String REVISION="voice-effects-v1";
    private VoiceEffects(){}
    public static void validate(String effect,int intensity){
        if(effect==null||!EFFECTS.contains(effect)||intensity<0||intensity>100)
            throw new IllegalArgumentException("Unsupported voice effect or intensity (0–100)");
    }
    public static String fingerprint(NewsConfig cfg){
        String effect=cfg.get("narrationEffect","none");
        int intensity=cfg.getInt("narrationEffectIntensity",75);
        validate(effect,intensity);
        return REVISION+"|"+effect+"|"+intensity;
    }
    public static NarrationResult apply(Path root,NewsConfig cfg,NarrationResult result,String effect,int intensity)throws Exception{
        validate(effect,intensity);
        if("none".equals(effect)||intensity==0)return result;
        Path wav=result.wav();
        Path temp=Files.createTempFile(wav.toAbsolutePath().getParent(),"voice-effect-",".wav");
        try{
            Path win=root.resolve(".venv-qwen3-tts/Scripts/python.exe"),linux=root.resolve(".venv-qwen3-tts/bin/python");
            String python=Files.isRegularFile(win)?win.toString():Files.isRegularFile(linux)?linux.toString():"python";
            ProcessRunner.run(new ProcessBuilder(python,root.resolve("tools/voice_effects.py").toString(),
                "--input",wav.toString(),"--output",temp.toString(),"--effect",effect,"--intensity",Integer.toString(intensity)),120);
            if(Files.size(temp)<44)throw new IOException("Voice effects returned invalid audio");
            // Python validates identical sample rate, channel count and frame length.
            Files.move(temp,wav,StandardCopyOption.REPLACE_EXISTING);
            Map<String,Object> metadata=new LinkedHashMap<>(Json.object(Json.read(result.metadata())));
            metadata.put("voiceEffect",effect);metadata.put("voiceEffectIntensity",intensity);metadata.put("voiceEffectRevision",REVISION);
            Json.write(result.metadata(),metadata);
            return result;
        }finally{Files.deleteIfExists(temp);}
    }
    public static NarrationResult apply(Path root,NewsConfig cfg,NarrationResult result)throws Exception{
        return apply(root,cfg,result,cfg.get("narrationEffect","none"),cfg.getInt("narrationEffectIntensity",75));
    }
}
