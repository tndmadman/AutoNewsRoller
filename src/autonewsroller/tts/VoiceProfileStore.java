package autonewsroller.tts;

import autonewsroller.util.Json;
import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.sound.sampled.AudioSystem;

/** Immutable, local, explicitly authorized reference recordings. No audio is sent to the controller. */
public final class VoiceProfileStore {
    public static final int MAX_BYTES=4*1024*1024;
    private final Path directory;
    private final String ffmpeg;
    public VoiceProfileStore(Path root,String ffmpeg){
        directory=root.resolve("output/runtime/voice_profiles/imported");this.ffmpeg=ffmpeg;
    }
    public List<String> ids(){
        if(!Files.isDirectory(directory))return List.of();
        try(var paths=Files.list(directory)){
            return paths.filter(p->VoiceSelection.validProfileId(p.getFileName().toString()))
                .filter(p->Files.isRegularFile(p.resolve("reference.wav"))&&Files.isRegularFile(p.resolve("profile.json")))
                .map(p->p.getFileName().toString()).sorted().limit(32).toList();
        }catch(IOException e){return List.of();}
    }
    public synchronized String save(Map<String,Object> body)throws Exception{
        if(!Boolean.TRUE.equals(body.get("authorized")))throw new IllegalArgumentException("Confirm you have permission to reproduce this voice");
        if(!(body.get("name") instanceof String name)||name.isBlank()||name.length()>48)
            throw new IllegalArgumentException("Enter a profile name, 1–48 characters");
        if(!(body.get("xvectorOnly") instanceof Boolean xvector))throw new IllegalArgumentException("Select transcript mode");
        String transcript=body.get("transcript") instanceof String t?t.trim():"";
        if(transcript.length()>3000||(!xvector&&transcript.isBlank()))throw new IllegalArgumentException("Enter the exact reference transcript or select x-vector only");
        if(!(body.get("audio") instanceof String encoded)||encoded.length()>((MAX_BYTES+2)/3)*4)
            throw new IllegalArgumentException("Upload a WAV or MP3 file up to 4 MiB");
        byte[] bytes;
        try{bytes=Base64.getDecoder().decode(encoded);}catch(IllegalArgumentException e){throw new IllegalArgumentException("Invalid audio upload");}
        if(bytes.length<16||bytes.length>MAX_BYTES)throw new IllegalArgumentException("Invalid audio size");
        String format=String.valueOf(body.get("format"));
        if(!Set.of("wav","mp3").contains(format))throw new IllegalArgumentException("Only WAV and MP3 supported");
        if(ids().size()>=32)throw new IllegalStateException("Local voice profile limit reached (32)");
        String slug=name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+","-").replaceAll("^-+|-+$","");
        if(slug.isEmpty())slug="voice";
        slug=slug.substring(0,Math.min(36,slug.length())).replaceAll("-+$","");
        String id=slug+"-"+UUID.randomUUID().toString().replace("-","").substring(0,12);
        Files.createDirectories(directory);
        Path temp=Files.createTempDirectory(directory,".import-");
        try{
            Path input=temp.resolve("input."+format),wav=temp.resolve("reference.wav"),log=temp.resolve("ffmpeg.log");
            Files.write(input,bytes);
            // Decode only the explicitly selected local file; bound the output length.
            Process process=new ProcessBuilder(ffmpeg,"-nostdin","-hide_banner","-loglevel","error","-protocol_whitelist","file,pipe","-f",format,
                "-i",input.toString(),"-map","0:a:0","-vn","-t","31","-ac","1","-ar","24000","-c:a","pcm_s16le","-f","wav","-y",wav.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try{
                if(!process.waitFor(60,TimeUnit.SECONDS)){process.destroyForcibly();throw new IOException("Audio conversion timed out");}
                if(process.exitValue()!=0)throw new IllegalArgumentException("Could not decode reference audio as "+format);
            }finally{if(process.isAlive())process.destroyForcibly();}
            var info=AudioSystem.getAudioFileFormat(wav.toFile());
            double seconds=info.getFrameLength()/info.getFormat().getFrameRate();
            if(!Double.isFinite(seconds)||seconds<3||seconds>30)throw new IllegalArgumentException("Reference must contain 3–30 seconds of audio");
            Files.deleteIfExists(input);Files.deleteIfExists(log);
            Json.write(temp.resolve("profile.json"),Map.of("id",id,"name",name.trim(),"authorized",true,
                "xvectorOnly",xvector,"transcript",xvector?"":transcript,"createdAt",Instant.now().toString(),"seconds",seconds));
            Files.move(temp,directory.resolve(id));
            return id;
        }finally{
            if(Files.isDirectory(temp))try(var walk=Files.walk(temp)){
                for(Path p:walk.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);
            }
        }
    }
}
