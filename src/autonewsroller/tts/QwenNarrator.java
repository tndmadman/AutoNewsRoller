package autonewsroller.tts;

import autonewsroller.gpu.GpuLane;
import autonewsroller.util.Json;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class QwenNarrator implements NarrationEngine {
    private final Path root;
    private final String url,mode;
    public QwenNarrator(Path root,String url){this(root,url,"fallback");}
    public QwenNarrator(Path root,String url,String mode){this.root=root;this.url=url;this.mode=mode;}
    public String name(){return "fallback".equals(mode)?"Qwen3 fallback":"qwen-design".equals(mode)?"Qwen3 VoiceDesign":"qwen-clone".equals(mode)?"Qwen3 Voice Clone":"Qwen3 CustomVoice";}
    public NarrationResult narrate(String text,String voice,Path output)throws Exception{
        Files.createDirectories(output.getParent());
        Path txt=output.resolveSibling(output.getFileName()+".txt");
        Files.writeString(txt,text,StandardCharsets.UTF_8);Files.deleteIfExists(output);
        try(GpuLane ignored=GpuLane.shared(root.resolve("output/runtime/gpu_ai_lane.lock"))){
            String py=Files.isRegularFile(root.resolve(".venv-qwen3-tts/Scripts/python.exe"))?root.resolve(".venv-qwen3-tts/Scripts/python.exe").toString():"python";
            ProcessBuilder b=new ProcessBuilder(py,root.resolve("tools/qwen3_tts.py").toString(),"--server",url,"--text-file",txt.toString(),"--output",output.toString(),"--voice",voice,"--mode","qwen-design".equals(mode)?"design":"qwen-clone".equals(mode)?"clone":"custom");
            ProcessRunner.run(b,1800);
        }
        if(!Files.isRegularFile(output)||Files.size(output)<128)throw new IllegalStateException("Qwen3-TTS did not create WAV");
        Path meta=output.resolveSibling(output.getFileName()+".json");
        Json.write(meta,Map.of("engine",name(),"voice",voice,"wav",output.toString()));
        System.out.println("TTS engine used: "+name());
        return new NarrationResult(name(),voice,output,meta);
    }
}
