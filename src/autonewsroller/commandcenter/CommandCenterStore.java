package autonewsroller.commandcenter;

import autonewsroller.config.SourceConfig;
import autonewsroller.config.NewsConfig;
import autonewsroller.meme.MemeWorthinessAnalyzer;
import autonewsroller.model.Article;
import autonewsroller.model.StoryCluster;
import autonewsroller.model.PoliticalVisualData;
import autonewsroller.orchestration.NewsPipeline;
import autonewsroller.orchestration.FailurePolicy;
import autonewsroller.safety.ContentSafetyService;
import autonewsroller.orchestration.ProductionMode;
import autonewsroller.orchestration.WorkerState;
import autonewsroller.util.Json;
import autonewsroller.util.Hashing;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;

public final class CommandCenterStore {
    private final Path statePath;
    private final BiasRegistry bias;
    private boolean autoQueue;
    private autonewsroller.tts.VoiceSelection narration=new autonewsroller.tts.VoiceSelection("auto","auto");
    public synchronized Map<String,Object> narrationSetting(){return narration.toMap();}
    private boolean workerHasVoice(Map<String,Object> worker,String id){
        if(worker==null||!(worker.get("capabilities") instanceof List<?> capabilities)||!capabilities.contains("voice_profiles_v1")
            ||!(worker.get("voiceProfiles") instanceof List<?> profiles)||!profiles.contains(id))return false;
        try{return Instant.parse(String.valueOf(worker.get("lastSeen"))).isAfter(Instant.now().minusSeconds(45));}
        catch(Exception ex){return false;}
    }
    public synchronized List<Map<String,Object>> voiceProfileWorkers(){
        List<Map<String,Object>> result=new ArrayList<>();
        for(var worker:workers.values()){
            boolean online=false;
            try{online=Instant.parse(String.valueOf(worker.get("lastSeen"))).isAfter(Instant.now().minusSeconds(45));}catch(Exception ignored){}
            boolean supported=worker.get("capabilities") instanceof List<?> caps&&caps.contains("voice_profiles_v1");
            List<String> ids=new ArrayList<>();
            if(supported&&worker.get("voiceProfiles") instanceof List<?> profiles)
                for(Object id:profiles.stream().limit(32).toList())
                    if(id instanceof String s&&autonewsroller.tts.VoiceSelection.validProfileId(s))ids.add(s);
            result.add(Map.of("id",String.valueOf(worker.getOrDefault("id","unknown")),"online",online,
                "supported",supported,"profiles",ids));
        }
        return result;
    }
    public synchronized Map<String,Object> narrationSettingsView(){
        return Map.of("selection",narration.toMap(),"options",narrationOptions(),"profileWorkers",voiceProfileWorkers());
    }
    public synchronized Map<String,List<String>> narrationOptions(){
        Set<String> ids=new TreeSet<>();
        for(var worker:workers.values())if(worker.get("voiceProfiles") instanceof List<?> profiles)
            for(Object id:profiles.stream().limit(32).toList())
                if(id instanceof String s&&autonewsroller.tts.VoiceSelection.validProfileId(s)&&workerHasVoice(worker,s))ids.add(s);
        if("qwen-clone".equals(narration.engine()))ids.add(narration.voice());
        return autonewsroller.tts.VoiceSelection.options(ids);
    }
    public synchronized Map<String,Object> setNarrationSetting(Map<String,Object> body){
        if(!body.containsKey("engine")||!body.containsKey("voice"))throw new IllegalArgumentException("engine and voice required");
        Map<String,Object> settings=new LinkedHashMap<>(narration.toMap());
        settings.putAll(body);
        var next=autonewsroller.tts.VoiceSelection.from(settings);
        if("qwen-clone".equals(next.engine())&&workers.values().stream().noneMatch(w->workerHasVoice(w,next.voice())))
            throw new IllegalArgumentException("No connected worker advertises this voice profile");
        var previous=narration;narration=next;
        try{persistRequired();}catch(java.io.UncheckedIOException failure){narration=previous;throw failure;}
        return narration.toMap();
    }
    // One mutable automatic detector setting. Legacy claim routing is immutable.
    private boolean automaticSafetyScanningEnabled=true;
    private final List<Map<String,Object>> safetySettingAudit=new ArrayList<>();
    private final double autoThreshold;
    private final int maxQueued;
    private final int leaseSeconds;
    private final double softWorthThreshold;
    private final double singleSourceAutoQueueThreshold;
    private final int failureMaxRetries;
    private final int failureRetryDelaySeconds;
    private final int leaseRecoveryMaxRetries;
    private final boolean pairFramingAfterStandard;
    private final Consumer<Map<String,Object>>eventSink;
    private final Map<String,Map<String,Object>>stories=new LinkedHashMap<>();
    private final Map<String,Map<String,Object>>feeds=new LinkedHashMap<>();
    private final Map<String,Map<String,Object>>workers=new LinkedHashMap<>();
    private final Map<String,Map<String,Object>>videos=new LinkedHashMap<>();
    private final Map<String,String>processedOperations=new LinkedHashMap<>();
    private long lastHeartbeatSave;
    private boolean stateDirty;
    private Map<String,Object>lastScan=new LinkedHashMap<>();
    private boolean scanning;
    private boolean memeEnabled=false,memeAutoAnalyze=false;
    private int memeThreshold=72,memeExcellent=85,memePrefilterMinimum=35,memeMaxAnalysisPerScan=40,memeMaxPending=60,memeMaxRetries=2;
    private int memeRecentLookbackHours=8,memeRecentSharePercent=90,memeExplorationPercent=25;
    private int memeOtherJobsPerAnalysis=2,highPriorityClaimsSinceMeme=0,recentMemeClaimsSinceOlder=0;

    /** Called by the server after construction; legacy constructor users remain unchanged. */
    public synchronized void configureMeme(NewsConfig cfg){
        memeEnabled=cfg.getBool("memeWorthinessEnabled",true);
        memeAutoAnalyze=cfg.getBool("memeWorthinessAutoAnalyze",true);
        memeThreshold=Math.max(0,Math.min(100,cfg.getInt("memeWorthinessThreshold",72)));
        memeExcellent=Math.max(memeThreshold,Math.min(100,cfg.getInt("memeWorthinessExcellentThreshold",85)));
        memePrefilterMinimum=Math.max(0,Math.min(100,cfg.getInt("memeWorthinessPrefilterMinimum",35)));
        memeMaxAnalysisPerScan=Math.max(0,Math.min(500,cfg.getInt("memeWorthinessMaxAnalysisPerScan",40)));
        memeMaxPending=Math.max(1,Math.min(1000,cfg.getInt("memeWorthinessMaxPending",60)));
        memeMaxRetries=Math.max(0,Math.min(10,cfg.getInt("memeWorthinessMaxRetries",2)));
        memeRecentLookbackHours=Math.max(1,Math.min(168,cfg.getInt("memeWorthinessRecentLookbackHours",8)));
        memeRecentSharePercent=Math.max(0,Math.min(100,cfg.getInt("memeWorthinessRecentSharePercent",90)));
        memeExplorationPercent=Math.max(0,Math.min(100,cfg.getInt("memeWorthinessExplorationPercent",25)));
        memeOtherJobsPerAnalysis=Math.max(1,Math.min(20,cfg.getInt("memeWorthinessOtherJobsPerAnalysis",2)));
    }

    public CommandCenterStore(Path statePath,BiasRegistry bias,boolean autoQueue,double autoThreshold,int maxQueued,Consumer<Map<String,Object>>eventSink){
        this(statePath,bias,autoQueue,autoThreshold,maxQueued,eventSink,180,0.74,0.82,3,20,3);
    }
    public CommandCenterStore(Path statePath,BiasRegistry bias,boolean autoQueue,double autoThreshold,int maxQueued,Consumer<Map<String,Object>>eventSink,int leaseSeconds){
        this(statePath,bias,autoQueue,autoThreshold,maxQueued,eventSink,leaseSeconds,0.74,0.82,3,20,3);
    }
    public CommandCenterStore(Path statePath,BiasRegistry bias,boolean autoQueue,double autoThreshold,int maxQueued,Consumer<Map<String,Object>>eventSink,int leaseSeconds,double softWorthThreshold,double singleSourceAutoQueueThreshold){
        this(statePath,bias,autoQueue,autoThreshold,maxQueued,eventSink,leaseSeconds,softWorthThreshold,singleSourceAutoQueueThreshold,3,20,3);
    }
    public CommandCenterStore(Path statePath,BiasRegistry bias,boolean autoQueue,double autoThreshold,int maxQueued,Consumer<Map<String,Object>>eventSink,int leaseSeconds,double softWorthThreshold,double singleSourceAutoQueueThreshold,int failureMaxRetries,int failureRetryDelaySeconds){
        this(statePath,bias,autoQueue,autoThreshold,maxQueued,eventSink,leaseSeconds,softWorthThreshold,singleSourceAutoQueueThreshold,failureMaxRetries,failureRetryDelaySeconds,3);
    }
    public CommandCenterStore(Path statePath,BiasRegistry bias,boolean autoQueue,double autoThreshold,int maxQueued,Consumer<Map<String,Object>>eventSink,int leaseSeconds,double softWorthThreshold,double singleSourceAutoQueueThreshold,int failureMaxRetries,int failureRetryDelaySeconds,int leaseRecoveryMaxRetries){
        this(statePath,bias,autoQueue,autoThreshold,maxQueued,eventSink,leaseSeconds,softWorthThreshold,
                singleSourceAutoQueueThreshold,failureMaxRetries,failureRetryDelaySeconds,leaseRecoveryMaxRetries,false);
    }
    public CommandCenterStore(Path statePath,BiasRegistry bias,boolean autoQueue,double autoThreshold,int maxQueued,Consumer<Map<String,Object>>eventSink,int leaseSeconds,double softWorthThreshold,double singleSourceAutoQueueThreshold,int failureMaxRetries,int failureRetryDelaySeconds,int leaseRecoveryMaxRetries,boolean pairFramingAfterStandard){
        this.pairFramingAfterStandard=pairFramingAfterStandard;
        this.statePath=statePath;this.bias=bias;this.autoQueue=autoQueue;this.autoThreshold=autoThreshold;this.maxQueued=Math.max(1,maxQueued);this.eventSink=eventSink;this.leaseSeconds=Math.max(30,leaseSeconds);
        this.softWorthThreshold=Math.max(0.0,Math.min(1.0,softWorthThreshold));
        this.singleSourceAutoQueueThreshold=Math.max(this.softWorthThreshold,Math.min(1.0,singleSourceAutoQueueThreshold));
        this.failureMaxRetries=Math.max(0,failureMaxRetries);
        this.failureRetryDelaySeconds=Math.max(0,failureRetryDelaySeconds);
        this.leaseRecoveryMaxRetries=Math.max(0,leaseRecoveryMaxRetries);
        load();
    }

    public synchronized void scanStarted(){
        scanning=true;
        lastScan=new LinkedHashMap<>(lastScan);
        lastScan.put("startedAt",Instant.now().toString());
        lastScan.put("status","SCANNING");
        emit("scan",Map.of("status","SCANNING"));
    }

    public synchronized void scanFailed(String error){
        scanning=false;lastScan.put("status","FAILED");lastScan.put("error",safe(error));lastScan.put("completedAt",Instant.now().toString());persistQuiet();
        emit("scan",Map.of("status","FAILED","error",safe(error)));
    }

    public synchronized void feedStarted(SourceConfig s){
        Map<String,Object>m=feed(s);m.put("status","SCANNING");m.put("startedAt",Instant.now().toString());m.remove("error");
        emit("feed",publicCopy(m));
    }

    public synchronized void feedSucceeded(SourceConfig s,int entries){
        Map<String,Object>m=feed(s);m.put("status","OK");m.put("entries",entries);m.put("lastSuccess",Instant.now().toString());m.remove("error");
        emit("feed",publicCopy(m));
    }

    public synchronized void feedFailed(SourceConfig s,String reason){
        Map<String,Object>m=feed(s);m.put("status","FAILED");m.put("error",safe(reason));m.put("lastFailure",Instant.now().toString());
        emit("feed",publicCopy(m));
    }

    public synchronized void applyDiscovery(NewsPipeline.DiscoveryResult result){
        scanning=false;
        lastScan=new LinkedHashMap<>(result.toMap());
        lastScan.remove("stories");
        lastScan.put("status","COMPLETE");

        for(NewsPipeline.DiscoveryItem item:result.items()){
            String id=item.cluster().id;
            Map<String,Object>m=stories.computeIfAbsent(id,k->new LinkedHashMap<>());
            String priorStatus=String.valueOf(m.getOrDefault("status",""));
            String decision=String.valueOf(m.getOrDefault("decision","AUTO"));

            m.put("id",id);
            m.put("fingerprint",item.cluster().fingerprint);
            m.put("topic",item.cluster().topic);
            m.put("score",item.score());
            m.put("verified",item.verified());
            m.put("verificationReason",item.verificationReason());
            if(item.verified()){m.remove("manualVerificationOverride");m.remove("softVerificationOverride");m.remove("verificationOverrideReason");}
            m.put("previouslyGenerated",item.previouslyGenerated());
            m.put("independentSources",item.factPackage().independentSourceCount());
            m.put("sourceCount",item.factPackage().sourceCount());
            m.put("confidence",item.factPackage().confidence());
            boolean softWorthy=!item.previouslyGenerated()
                    &&item.factPackage().independentSourceCount()>=1
                    &&item.score()>=softWorthThreshold;
            boolean manualWorth=Boolean.TRUE.equals(m.get("manualWorth"))||"WORTH".equals(decision)||"MAKE".equals(decision);
            boolean suppressed="SKIP".equals(decision);
            m.put("softWorthy",softWorthy&&!item.verified());
            m.put("worthy",!suppressed&&(item.verified()||softWorthy||manualWorth));
            m.put("publishers",new ArrayList<>(item.cluster().publishers()));
            m.put("category",item.cluster().articles.isEmpty()?"general":item.cluster().articles.get(0).category());
            m.put("sourceUrls",item.cluster().articles.stream().map(Article::url).distinct().toList());
            m.put("latestPublishedAt",item.cluster().articles.stream().map(Article::publishedAt).filter(Objects::nonNull).max(Comparator.naturalOrder()).map(Instant::toString).orElse(""));
            NewsPipeline.Candidate stable=retainEnrichedEvidence(item.candidate(),m.get("candidate"));
            m.put("candidate",stable.toMap());
            String memeHash=MemeWorthinessAnalyzer.fingerprint(stable.cluster());
            String oldMemeHash=String.valueOf(m.getOrDefault("memeAnalysisInputHash",""));
            m.put("memeAnalysisInputHash",memeHash);
            m.put("memePrefilterScore",MemeWorthinessAnalyzer.prefilter(stable.cluster()));
            if(!memeHash.equals(oldMemeHash)){
                m.put("memeAnalysisStatus",oldMemeHash.isEmpty()?"NOT_SCORED":"STALE");
                m.put("memeAnalysisAttempts",0);
                m.remove("memeRetryNotBefore");
                m.remove("memeAnalysisClaimId");m.remove("memeAssignedWorker");
                m.remove("memeAnalysisLeaseUntil");m.remove("memeClaimInputHash");
                if(!oldMemeHash.isEmpty())m.put("memeAnalysisError","Source evidence changed; prior score is stale.");
            }else m.putIfAbsent("memeAnalysisStatus","NOT_SCORED");
            m.put("sourceMix",bias.mix(item.cluster().publishers()));
            boolean politicalCandidate=PoliticalFramingAnalyzer.likelyPolitical(item.cluster())||
                    Boolean.TRUE.equals(m.get("manualFramingRequested"));
            m.put("politicalCandidate",politicalCandidate);
            String framingInputHash=framingFingerprint(stable.cluster());
            m.put("biasAnalysisInputHash",framingInputHash);
            String analyzedInputHash=String.valueOf(m.getOrDefault("framingInputHash",""));
            if(politicalCandidate&&!framingInputHash.equals(analyzedInputHash)){
                String biasStatus=String.valueOf(m.getOrDefault("biasAnalysisStatus",""));
                if(!"ANALYZING".equals(biasStatus)){
                    m.put("biasAnalysisStatus","QUEUED");
                    m.put("biasAnalysisQueuedAt",Instant.now().toString());
                    m.remove("biasAnalysisError");
                }
            }else if(!politicalCandidate&&!m.containsKey("framingAnalysis")){
                m.put("biasAnalysisStatus","NOT_POLITICAL");
            }
            m.put("decision",decision);
            m.put("lastSeen",Instant.now().toString());

            if(priorStatus.isBlank()){
                if(item.previouslyGenerated())m.put("status","COMPLETE_HISTORY");
                else if(item.verified())m.put("status","VERIFIED");
                else if(softWorthy)m.put("status","WORTHY");
                else m.put("status","DISCOVERED");
                m.put("stage","DISCOVERED");m.put("progress",item.verified()?12:softWorthy?10:6);
                m.put("firstSeen",Instant.now().toString());
            }else if(!terminalOrManual(priorStatus)){
                if(item.previouslyGenerated())m.put("status","COMPLETE_HISTORY");
                else if(item.verified())m.put("status","VERIFIED");
                else if(softWorthy)m.put("status","WORTHY");
                else m.put("status","DISCOVERED");
            }
        }

        if(autoQueue){
            int depth=queueDepth();
            List<Map<String,Object>>eligible=stories.values().stream()
                    .filter(x->"AUTO".equals(String.valueOf(x.getOrDefault("decision","AUTO"))))
                    .filter(x->!Boolean.TRUE.equals(x.get("previouslyGenerated")))
                    .filter(x->{
                        boolean verified=Boolean.TRUE.equals(x.get("verified"));
                        boolean soft=Boolean.TRUE.equals(x.get("softWorthy"));
                        double score=number(x.get("score"));
                        return (verified&&"VERIFIED".equals(String.valueOf(x.get("status")))&&score>=autoThreshold)
                                ||(soft&&"WORTHY".equals(String.valueOf(x.get("status")))&&score>=singleSourceAutoQueueThreshold);
                    })
                    .sorted(Comparator.comparingDouble((Map<String,Object>x)->number(x.get("score"))).reversed())
                    .toList();
            for(Map<String,Object>m:eligible){
                if(depth>=maxQueued)break;
                boolean verified=Boolean.TRUE.equals(m.get("verified"));
                m.put("status","QUEUED");m.put("queuedAt",Instant.now().toString());m.put("stage","QUEUED");m.put("progress",15);
                markStandardPairQueued(m);
                if(!verified){
                    m.put("softVerificationOverride",true);
                    m.put("verificationOverrideReason","High-scoring single-source story auto-queued under the relaxed Command Center rule.");
                }
                depth++;emit("story",publicStory(m));
            }
        }
        if(memeEnabled&&memeAutoAnalyze)scheduleMemeAnalyses();
        persistQuiet();
        emit("scan",new LinkedHashMap<>(lastScan));
    }

    public synchronized Map<String,Object> action(String storyId,String action){
        return action(storyId,action,"");
    }
    public synchronized Map<String,Object> action(String storyId,String action,String operationId){
        Map<String,Object>m=requireStory(storyId);
        String a=action==null?"":action.trim().toUpperCase(Locale.ROOT);
        // The retry button on a failed SECOND video should retry ONLY the framing
        // review. Never overwrite/re-render an already successful first video.
        if("FAILED".equals(m.get("status"))&&"FRAMING_FAILED".equals(m.get("pairedVideoState"))
                &&Set.of("MAKE","QUEUE","WORTH","WORTH_IT","WORTH-IT").contains(a))
            return action(storyId,"MAKE_FRAMING_EXPOSURE",operationId);
        String identity="action:"+storyId+":"+a;
        if(alreadyHandled(operationId,identity))return publicStory(m);
        String status=String.valueOf(m.getOrDefault("status",""));
        if(("MAKE".equals(a)||"QUEUE".equals(a)||"WORTH".equals(a)||"WORTH_IT".equals(a)||"WORTH-IT".equals(a))
                &&("QUEUED".equals(status)||"PRODUCING".equals(status)))return publicStory(m);
        if(("MAKE".equals(a)||"QUEUE".equals(a)||"WORTH".equals(a)||"WORTH_IT".equals(a)||"WORTH-IT".equals(a))
                &&("COMPLETE".equals(status)||"COMPLETE_HISTORY".equals(status)))
            throw new IllegalStateException("Completed video cannot be queued again with MAKE/WORTH; use RE-MAKE.");
        if("MAKE_MEME".equals(a)||"REMAKE_MEME".equals(a)){
            if(!(m.get("candidate") instanceof Map<?,?>))
                throw new IllegalStateException("MEME_EVIDENCE_MISSING: No RSS source candidate");
            NewsPipeline.Candidate candidate=NewsPipeline.Candidate.fromMap(Json.object(m.get("candidate")));
            if(candidate.cluster().articles.stream().noneMatch(article->
                    !article.title().isBlank()&&!article.publisher().isBlank()&&!article.url().isBlank()))
                throw new IllegalStateException("MEME_EVIDENCE_MISSING: Attributed title and URL required");
            if("REMAKE_MEME".equals(a)&&!hasCompletedMeme(storyId))
                throw new IllegalStateException("No completed meme version exists to remake");
            if("QUEUED".equals(status)||"PRODUCING".equals(status)){
                if(ProductionMode.fromPersisted(m.get("productionMode"))!=ProductionMode.MEME_RAGEBAIT
                        &&!Boolean.TRUE.equals(m.get("pendingMemeRequest"))){
                    m.put("pendingMemeRequest",true);m.put("pendingMemeKind",a);
                    m.put("pendingMemeAt",Instant.now().toString());
                    m.put("updatedAt",Instant.now().toString());
                }
            }else{
                queueMeme(m,a);
            }
            remember(operationId,identity);persistRequired();Map<String,Object>pub=publicStory(m);
            emit("story",pub);return pub;
        }
        if("PRODUCING".equals(status)&&!("CANCEL".equals(a)||"CANCELLED".equals(a)))
            throw new IllegalStateException("Job is being produced. Wait for completion before changing its decision.");
        switch(a){
            case "CANCEL","CANCELLED"->{
                if(!("QUEUED".equals(status)||"PRODUCING".equals(status)))
                    throw new IllegalStateException("Only queued or producing work can be cancelled.");
                // Fencing must precede acknowledgement. The old worker no
                // longer owns this job even if its last heartbeat was recent.
                m.put("status","CANCELLED");m.put("stage","CANCELLED");
                m.put("decision","CANCEL");m.put("progress",0);
                m.put("detail","Job cancelled by operator; former worker claim revoked");
                m.put("cancelledAt",Instant.now().toString());
                m.put("manualWorth",false);m.put("worthy",false);
                m.remove("assignedWorker");m.remove("claimId");clearLease(m);
                // Deliberately queued work always starts a new epoch; do not
                // recycle the cancelled checkpoint or delete historical video.
                m.remove("productionEpoch");
                m.remove("pendingMemeRequest");m.remove("pendingMemeKind");m.remove("pendingMemeAt");
                if("STANDARD_PRODUCING".equals(m.get("pairedVideoState"))
                        ||"STANDARD_QUEUED".equals(m.get("pairedVideoState")))
                    m.put("pairedVideoState","STANDARD_CANCELLED");
                if("FRAMING_PRODUCING".equals(m.get("pairedVideoState"))
                        ||"FRAMING_QUEUED".equals(m.get("pairedVideoState")))
                    m.put("pairedVideoState","FRAMING_CANCELLED");
            }
            case "MAKE","QUEUE"->{
                boolean verified=Boolean.TRUE.equals(m.get("verified"));
                m.put("manualWorth",true);m.put("worthy",true);m.put("decision","MAKE");m.put("status","QUEUED");m.put("productionMode","STANDARD");m.put("queuedAt",Instant.now().toString());m.put("stage","QUEUED");m.put("progress",15);m.remove("error");clearLease(m);resetFailureRetryState(m);markStandardPairQueued(m);
                m.remove("softVerificationOverride");
                if(!verified){
                    m.put("manualVerificationOverride",true);
                    m.put("verificationOverrideReason","User explicitly selected MAKE VIDEO before automatic independent-source verification passed.");
                }else{
                    m.remove("manualVerificationOverride");m.remove("verificationOverrideReason");
                }
            }
            case "WORTH","WORTH_IT","WORTH-IT"->{
                boolean verified=Boolean.TRUE.equals(m.get("verified"));
                m.put("manualWorth",true);m.put("worthy",true);m.put("decision","WORTH");m.put("status","QUEUED");m.put("productionMode","STANDARD");m.put("queuedAt",Instant.now().toString());m.put("stage","QUEUED");m.put("progress",15);m.remove("error");clearLease(m);resetFailureRetryState(m);markStandardPairQueued(m);
                m.remove("softVerificationOverride");
                if(!verified){
                    m.put("manualVerificationOverride",true);
                    m.put("verificationOverrideReason","User marked this story WORTH IT before automatic independent-source verification passed.");
                }else{
                    m.remove("manualVerificationOverride");m.remove("verificationOverrideReason");
                }
            }
            case "REMAKE","RE-MAKE"->{
                if(!"COMPLETE".equals(String.valueOf(m.get("status"))))
                    throw new IllegalStateException("Only a completed video can be re-made.");
                if(currentVideo(m)==null)
                    throw new IllegalStateException("No completed local video version is available to re-make.");
                m.put("manualWorth",true);m.put("worthy",true);m.put("decision","REMAKE");m.put("productionMode","STANDARD");
                m.put("status","QUEUED");m.put("queuedAt",Instant.now().toString());m.put("stage","QUEUED");m.put("progress",15);
                m.put("remakeCount",integer(m.get("remakeCount"))+1);m.put("remakeQueuedAt",Instant.now().toString());
                m.put("detail","Re-make queued; previous completed video retained in archive");
                m.remove("error");clearLease(m);resetFailureRetryState(m);clearCurrentPublicationState(m);clearCurrentMediaResult(m);
                markStandardPairQueued(m);
            }
            case "MAKE_FRAMING_EXPOSURE","REMAKE_FRAMING_EXPOSURE"->{
                if("QUEUED".equals(status))throw new IllegalStateException("Another video is already queued.");
                if(!(m.get("candidate") instanceof Map<?,?>))
                    throw new IllegalStateException("INSUFFICIENT_FRAMING_EVIDENCE: No source article available.");
                NewsPipeline.Candidate candidate=NewsPipeline.Candidate.fromMap(Json.object(m.get("candidate")));
                if(candidate.cluster().articles.stream().noneMatch(article->
                        !article.title().isBlank()&&!article.publisher().isBlank()&&!article.url().isBlank()))
                    throw new IllegalStateException("INSUFFICIENT_FRAMING_EVIDENCE: An attributed article headline and URL are required.");
                if("REMAKE_FRAMING_EXPOSURE".equals(a)&&!"COMPLETE".equals(status))
                    throw new IllegalStateException("Only completed videos can be remade.");
                if("COMPLETE".equals(status)&&currentVideo(m)==null)
                    throw new IllegalStateException("Existing version missing; cannot archive.");
                m.put("manualWorth",true);m.put("worthy",true);m.put("decision",a);
                m.put("manualFramingRequested",true);m.put("politicalCandidate",true);
                // A manual review is independent of any historical automatic pair.
                if(!pairFramingAfterStandard)m.remove("pairedVideoState");
                else if("FRAMING_FAILED".equals(m.get("pairedVideoState")))
                    m.put("pairedVideoState","FRAMING_QUEUED");
                m.put("productionMode",ProductionMode.FRAMING_EXPOSURE.name());
                m.put("status","QUEUED");m.put("queuedAt",Instant.now().toString());m.put("progress",15);
                m.remove("error");clearLease(m);resetFailureRetryState(m);
                m.remove("manualVerificationOverride");m.remove("softVerificationOverride");
                if("COMPLETE".equals(status)){
                    m.put("remakeCount",integer(m.get("remakeCount"))+1);
                    clearCurrentPublicationState(m);clearCurrentMediaResult(m);
                }
                String inputHash=String.valueOf(m.getOrDefault("biasAnalysisInputHash",""));
                String analyzedHash=String.valueOf(m.getOrDefault("framingInputHash",""));
                if(!"COMPLETE".equals(String.valueOf(m.get("biasAnalysisStatus")))||!inputHash.equals(analyzedHash)){
                    if(!"ANALYZING".equals(String.valueOf(m.get("biasAnalysisStatus")))){
                        m.put("biasAnalysisStatus","QUEUED");
                        m.put("biasAnalysisQueuedAt",Instant.now().toString());m.remove("biasAnalysisError");
                    }
                    m.put("stage","WAITING_FOR_FRAMING_ANALYSIS");
                    m.put("detail","Waiting for political framing analysis");
                }else{
                    m.put("stage","QUEUED");m.put("detail","Waiting for compatible framing worker");
                }
            }
            case "HOLD"->{
                if("FRAMING_QUEUED".equals(m.get("pairedVideoState")))
                    m.put("pairedVideoState","FRAMING_HELD");
                m.put("decision","HOLD");m.put("status","HOLD");m.put("stage","HOLD");m.put("progress",10);
                m.remove("manualVerificationOverride");m.remove("softVerificationOverride");m.remove("verificationOverrideReason");
            }
            case "SKIP","NOT_WORTH","NOT-WORTH"->{
                if("FRAMING_QUEUED".equals(m.get("pairedVideoState")))
                    m.put("pairedVideoState","FRAMING_SKIPPED");
                m.put("manualWorth",false);m.put("worthy",false);m.put("decision","SKIP");m.put("status","SKIPPED");m.put("stage","SKIPPED");m.put("progress",0);
                m.remove("manualVerificationOverride");m.remove("softVerificationOverride");m.remove("verificationOverrideReason");
            }
            case "AUTO"->{
                m.put("manualWorth",false);m.put("decision","AUTO");m.put("productionMode","STANDARD");m.remove("error");resetFailureRetryState(m);m.remove("manualVerificationOverride");m.remove("softVerificationOverride");m.remove("verificationOverrideReason");
                boolean verified=Boolean.TRUE.equals(m.get("verified"));
                boolean soft=Boolean.TRUE.equals(m.get("softWorthy"));
                boolean worthy=verified||soft;
                m.put("worthy",worthy);
                if(Boolean.TRUE.equals(m.get("previouslyGenerated")))m.put("status","COMPLETE_HISTORY");
                else if(autoQueue&&queueDepth()<maxQueued&&((verified&&number(m.get("score"))>=autoThreshold)||(soft&&number(m.get("score"))>=singleSourceAutoQueueThreshold))){
                    m.put("status","QUEUED");m.put("queuedAt",Instant.now().toString());m.put("stage","QUEUED");m.put("progress",15);
                    markStandardPairQueued(m);
                    if(!verified){
                        m.put("softVerificationOverride",true);
                        m.put("verificationOverrideReason","High-scoring single-source story auto-queued under the relaxed Command Center rule.");
                    }
                }else if(verified){m.put("status","VERIFIED");m.put("stage","DISCOVERED");m.put("progress",12);}
                else if(soft){m.put("status","WORTHY");m.put("stage","DISCOVERED");m.put("progress",10);}
                else {m.put("status","DISCOVERED");m.put("stage","DISCOVERED");m.put("progress",6);}
            }
            default->throw new IllegalArgumentException("Unknown action: "+action);
        }
        m.put("updatedAt",Instant.now().toString());remember(operationId,identity);persistRequired();Map<String,Object>pub=publicStory(m);emit("story",pub);return pub;
    }

    /** An independent meme request waits for an occupied per-story slot, including a paired review. */
    private void queueMeme(Map<String,Object>m,String action){
        boolean hadCompleted="COMPLETE".equals(m.get("status"));
        m.remove("pendingMemeRequest");m.remove("pendingMemeKind");m.remove("pendingMemeAt");
        m.put("manualWorth",true);m.put("worthy",true);m.put("decision",action);
        m.put("productionMode",ProductionMode.MEME_RAGEBAIT.name());
        m.put("status","QUEUED");m.put("queuedAt",Instant.now().toString());
        m.put("stage","QUEUED");m.put("detail","Meme roast waiting for a compatible worker");
        m.put("progress",15);m.put("updatedAt",Instant.now().toString());m.remove("error");
        clearLease(m);resetFailureRetryState(m);
        m.remove("manualVerificationOverride");m.remove("softVerificationOverride");
        if(hadCompleted)clearCurrentPublicationState(m);
        clearCurrentMediaResult(m);
    }
    private void activatePendingMeme(Map<String,Object>m){
        if(Boolean.TRUE.equals(m.get("pendingMemeRequest"))
                &&!("QUEUED".equals(m.get("status"))||"PRODUCING".equals(m.get("status"))))
            queueMeme(m,String.valueOf(m.getOrDefault("pendingMemeKind","MAKE_MEME")));
    }
    private boolean hasCompletedMeme(String storyId){
        return videos.values().stream().anyMatch(v->storyId.equals(String.valueOf(v.get("storyId")))
                &&ProductionMode.fromPersisted(v.get("productionMode"))==ProductionMode.MEME_RAGEBAIT);
    }

    public synchronized Map<String,Object> claim(String workerId,Map<String,Object>settings){
        recoverExpiredLeases(true);
        recoverExpiredBiasLeases(true);
        // A permanently occupied video/political queue previously starved meme
        // discovery entirely. Give one meme assessment a bounded turn after
        // N higher-priority claims, while preserving the usual video-first order.
        if(highPriorityClaimsSinceMeme>=memeOtherJobsPerAnalysis){
            Map<String,Object>fairMeme=claimMemeAnalysis(workerId);
            if(fairMeme!=null){
                highPriorityClaimsSinceMeme=0;
                return fairMeme;
            }
        }

        Optional<Map<String,Object>>bestVideo=stories.values().stream()
                .filter(x->"QUEUED".equals(String.valueOf(x.get("status"))))
                .filter(CommandCenterStore::retryReady)
                .filter(x->claimEligible(x,workerId))
                .sorted((a,b)->{
                    int retryCmp=Integer.compare(integer(a.get("failureCount")),integer(b.get("failureCount")));
                    return retryCmp!=0?retryCmp:Double.compare(number(b.get("score")),number(a.get("score")));
                })
                .findFirst();
        if(bestVideo.isPresent()){
            if(highPriorityClaimsSinceMeme<memeOtherJobsPerAnalysis)
                highPriorityClaimsSinceMeme++;
            Map<String,Object>m=bestVideo.get();
            Instant claimedAt=Instant.now();
            if("STANDARD_QUEUED".equals(m.get("pairedVideoState"))
                    &&ProductionMode.fromPersisted(m.get("productionMode"))==ProductionMode.STANDARD)
                m.put("pairedVideoState","STANDARD_PRODUCING");
            if("FRAMING_QUEUED".equals(m.get("pairedVideoState"))
                    &&ProductionMode.fromPersisted(m.get("productionMode"))==ProductionMode.FRAMING_EXPOSURE)
                m.put("pairedVideoState","FRAMING_PRODUCING");
            m.putIfAbsent("productionEpoch",UUID.randomUUID().toString());
            m.put("claimId",UUID.randomUUID().toString());m.put("status","PRODUCING");m.put("assignedWorker",workerId);m.put("jobStartedAt",claimedAt.toString());m.put("stage","VERIFY");m.put("progress",18);m.put("detail","Claimed by "+workerId);m.remove("error");m.remove("retryNotBefore");
            m.put("claimContentSafetyScanningEnabled",true); // compatibility: normal production route
            m.put("claimImageSafetyScanningEnabled",automaticSafetyScanningEnabled);
            m.put("claimAutomaticSafetyScanningEnabled",automaticSafetyScanningEnabled);
            int claimCount=integer(m.get("claimCount"))+1;m.put("claimCount",claimCount);m.remove("failureType");
            appendProductionAttempt(m,claimedAt,Map.of("event","CLAIMED","attempt",claimCount,"worker",workerId,"stage","VERIFY","automaticSafetyScanningEnabled",automaticSafetyScanningEnabled));
            renewLease(m);
            persistRequired();emit("story",publicStory(m));
            Map<String,Object>job=new LinkedHashMap<>();
            job.put("jobType","VIDEO");job.put("productionMode",ProductionMode.fromPersisted(m.get("productionMode")).name());job.put("jobId",m.get("id"));job.put("candidate",m.get("candidate"));Map<String,Object>claimSettings=new LinkedHashMap<>(settings);claimSettings.put("contentSafetyScanningEnabled",true);claimSettings.put("imageSafetyScanningEnabled",automaticSafetyScanningEnabled);claimSettings.put("automaticSafetyScanningEnabled",automaticSafetyScanningEnabled);claimSettings.put("narration",narration.toMap());job.put("settings",claimSettings);job.put("topic",m.get("topic"));job.put("leaseSeconds",leaseSeconds);
            job.put("claimId",m.get("claimId"));job.put("productionEpoch",m.get("productionEpoch"));job.put("attemptNumber",claimCount);job.put("manualVerificationOverride",Boolean.TRUE.equals(m.get("manualVerificationOverride")));job.put("softVerificationOverride",Boolean.TRUE.equals(m.get("softVerificationOverride")));job.put("worthy",Boolean.TRUE.equals(m.get("worthy")));
            Map<String,Object>sourceMix=m.get("sourceMix") instanceof Map<?,?>?Json.object(m.get("sourceMix")):Map.of();
            Map<String,Object>framing=m.get("framingAnalysis") instanceof Map<?,?>?Json.object(m.get("framingAnalysis")):Map.of();
            PoliticalVisualData political=PoliticalVisualData.from(
                    Boolean.TRUE.equals(m.get("politicalCandidate")),
                    sourceMix,
                    framing,
                    String.valueOf(m.getOrDefault("biasAnalysisStatus","")),
                    String.valueOf(m.getOrDefault("biasAnalysisError",""))
            );
            job.put("politicalVisualData",political.toMap());
            if(ProductionMode.fromPersisted(m.get("productionMode"))==ProductionMode.FRAMING_EXPOSURE){
                job.put("framingContentFingerprint",m.getOrDefault("biasAnalysisInputHash",""));
                job.put("framingAnalysis",new LinkedHashMap<>(framing));
            }
            return job;
        }

        Optional<Map<String,Object>>bestBias=stories.values().stream()
                .filter(x->"QUEUED".equals(String.valueOf(x.get("biasAnalysisStatus"))))
                .filter(x->x.get("candidate") instanceof Map<?,?>)
                .sorted(Comparator.comparingDouble((Map<String,Object>x)->number(x.get("score"))).reversed())
                .findFirst();
        if(bestBias.isEmpty()){
            Map<String,Object>onlyMeme=claimMemeAnalysis(workerId);
            if(onlyMeme!=null)highPriorityClaimsSinceMeme=0;
            return onlyMeme;
        }
        if(highPriorityClaimsSinceMeme<memeOtherJobsPerAnalysis)
            highPriorityClaimsSinceMeme++;
        Map<String,Object>m=bestBias.get();
        m.put("biasAnalysisStatus","ANALYZING");m.put("biasAssignedWorker",workerId);
        m.put("biasClaimInputHash",m.getOrDefault("biasAnalysisInputHash",""));
        m.put("biasAnalysisStartedAt",Instant.now().toString());
        m.put("biasAnalysisLeaseUntil",Instant.now().plusSeconds(leaseSeconds).toString());m.remove("biasAnalysisError");
        persistRequired();emit("story",publicStory(m));
        Map<String,Object>job=new LinkedHashMap<>();
        job.put("jobType","POLITICAL_ANALYSIS");job.put("jobId",m.get("id"));job.put("candidate",m.get("candidate"));job.put("topic",m.get("topic"));job.put("leaseSeconds",leaseSeconds);
        job.put("analysisInputFingerprint",m.get("biasClaimInputHash"));
        return job;
    }

    public synchronized void progress(String jobId,WorkerState state){progress(jobId,state,"","");}
    public synchronized void progress(String jobId,WorkerState state,String workerId){progress(jobId,state,workerId,"");}
    public synchronized void progress(String jobId,WorkerState state,String workerId,String claimId){
        Map<String,Object>m=stories.get(jobId);
        if(m==null||!workerOwnsActiveJob(m,workerId,claimId))return;
        String detail=state.detail()==null?"":state.detail();
        m.put("stage",state.stage().name());m.put("detail",detail);m.put("progress",Math.max(number(m.get("progress")),stageProgress(state.stage().name())));m.put("updatedAt",Instant.now().toString());renewLease(m);
        if(detail.startsWith("KOKORO USED")){m.put("ttsEngine","Kokoro");m.put("ttsVoice",valueAfter(detail,"voice="));}
        else if(detail.startsWith("QWEN3 SELECTED USED")){m.put("ttsEngine","Qwen3");m.put("ttsVoice",valueAfter(detail,"voice="));}
        else if(detail.startsWith("QWEN3 FALLBACK USED")){m.put("ttsEngine","Qwen3 fallback");m.put("ttsVoice",valueAfter(detail,"voice="));}
        else if(detail.startsWith("KOKORO FAILED"))m.put("kokoroFailure",detail);
        if(detail.startsWith("COMFYUI USED")){m.put("visualMode","ComfyUI + procedural cards");m.put("comfyCheckpoint",valueAfter(detail,"checkpoint="," image="));}
        else if(detail.startsWith("COMFYUI FALLBACK")||detail.startsWith("COMFYUI SKIPPED")||detail.startsWith("COMFYUI FAILED")){m.put("visualMode","ComfyUI failed");m.put("comfyStatus",detail);}
        persistQuiet();emit("story",publicStory(m));
    }

    public synchronized void heartbeat(String workerId,Map<String,Object>payload){
        Map<String,Object>m=new LinkedHashMap<>(payload);m.put("id",workerId);m.put("lastSeen",Instant.now().toString());workers.put(workerId,m);
        String currentJob=String.valueOf(payload.getOrDefault("currentJob",""));
        if(!currentJob.isBlank()){
            Map<String,Object>story=stories.get(currentJob);
            if(story!=null&&"PRODUCING".equals(String.valueOf(story.get("status")))&&workerId.equals(String.valueOf(story.get("assignedWorker")))
                    &&activeLease(story,workerId,String.valueOf(payload.getOrDefault("claimId","")))){
                renewLease(story);
            }else if(story!=null&&"ANALYZING".equals(String.valueOf(story.get("memeAnalysisStatus")))
                    &&workerId.equals(String.valueOf(story.get("memeAssignedWorker")))
                    &&String.valueOf(payload.getOrDefault("claimId","")).equals(String.valueOf(story.get("memeAnalysisClaimId")))){
                story.put("memeAnalysisLeaseUntil",Instant.now().plusSeconds(leaseSeconds).toString());
            }else if(story!=null&&"ANALYZING".equals(String.valueOf(story.get("biasAnalysisStatus")))&&workerId.equals(String.valueOf(story.get("biasAssignedWorker")))){
                story.put("biasAnalysisLeaseUntil",Instant.now().plusSeconds(leaseSeconds).toString());
            }
        }
        if(System.currentTimeMillis()-lastHeartbeatSave>=5000){persistRequired();lastHeartbeatSave=System.currentTimeMillis();}
        emit("worker",publicCopy(m));
    }

    public synchronized Map<String,Object> queuePoliticalAnalysis(String storyId){return queuePoliticalAnalysis(storyId,"");}
    public synchronized Map<String,Object> queuePoliticalAnalysis(String storyId,String operationId){
        Map<String,Object>m=requireStory(storyId);
        String identity="bias:"+storyId;
        if(alreadyHandled(operationId,identity))return publicStory(m);
        if("QUEUED".equals(m.get("biasAnalysisStatus"))||"ANALYZING".equals(m.get("biasAnalysisStatus")))return publicStory(m);
        m.put("politicalCandidate",true);m.put("biasAnalysisStatus","QUEUED");m.put("biasAnalysisQueuedAt",Instant.now().toString());
        m.remove("biasAnalysisError");m.remove("biasAssignedWorker");m.remove("biasAnalysisLeaseUntil");
        remember(operationId,identity);persistRequired();Map<String,Object>pub=publicStory(m);emit("story",pub);return pub;
    }

    public synchronized void politicalAnalysisComplete(String storyId,Map<String,Object>result,String workerId){
        Map<String,Object>m=requireStory(storyId);
        m.put("framingAnalysis",deepCopyMap(result));
        m.put("framingInputHash",String.valueOf(m.getOrDefault("biasClaimInputHash",m.getOrDefault("biasAnalysisInputHash",""))));
        m.remove("biasClaimInputHash");
        m.put("biasAnalysisStatus",String.valueOf(m.getOrDefault("framingInputHash",""))
                .equals(String.valueOf(m.getOrDefault("biasAnalysisInputHash","")))?"COMPLETE":"QUEUED");m.put("biasAnalyzedAt",Instant.now().toString());m.put("biasAnalyzedBy",workerId);
        m.remove("biasAnalysisError");m.remove("biasAssignedWorker");m.remove("biasAnalysisLeaseUntil");
        persistQuiet();emit("story",publicStory(m));
    }

    /**
     * Commit analysis and its exact article snapshot together. A stale worker must
     * never overwrite the controller's newer candidate or invalidate its fingerprint.
     */
    public synchronized void politicalAnalysisComplete(String storyId,Map<String,Object>result,
            String workerId,NewsPipeline.Candidate prepared,String claimedFingerprint){
        Map<String,Object>m=requireStory(storyId);
        if(!"ANALYZING".equals(m.get("biasAnalysisStatus"))
                ||!workerId.equals(String.valueOf(m.getOrDefault("biasAssignedWorker","")))
                ||claimedFingerprint.isBlank()
                ||!claimedFingerprint.equals(String.valueOf(m.getOrDefault("biasClaimInputHash","")))
                ||!claimedFingerprint.equals(String.valueOf(m.getOrDefault("biasAnalysisInputHash",""))))
            throw new IllegalStateException("STALE_FRAMING_EVIDENCE: Political analysis claim superseded");
        if(!(m.get("candidate") instanceof Map<?,?>))
            throw new IllegalStateException("STALE_FRAMING_EVIDENCE: Missing original analysis candidate");
        NewsPipeline.Candidate original=NewsPipeline.Candidate.fromMap(Json.object(m.get("candidate")));
        StoryCluster before=original.cluster(),after=prepared.cluster();
        if(!before.id.equals(after.id)||!before.topic.equals(after.topic)
                ||!before.fingerprint.equals(after.fingerprint)
                ||before.articles.size()!=after.articles.size())
            throw new IllegalStateException("STALE_FRAMING_EVIDENCE: Analysis changed story identity");
        for(int i=0;i<before.articles.size();i++){
            Article prior=before.articles.get(i),next=after.articles.get(i);
            Map<String,Object>oldFields=new LinkedHashMap<>(prior.toMap());
            Map<String,Object>newFields=new LinkedHashMap<>(next.toMap());
            oldFields.remove("bodyText");newFields.remove("bodyText");
            if(!oldFields.equals(newFields)
                    ||(!prior.bodyText().isBlank()&&!prior.bodyText().equals(next.bodyText())))
                throw new IllegalStateException("STALE_FRAMING_EVIDENCE: Analysis substituted article content");
        }
        String revised=framingFingerprint(after);
        m.put("candidate",prepared.toMap());
        m.put("biasAnalysisInputHash",revised);
        m.put("framingInputHash",revised);
        m.put("framingAnalysis",deepCopyMap(result));
        m.put("biasAnalysisStatus","COMPLETE");
        m.put("biasAnalyzedAt",Instant.now().toString());
        m.put("biasAnalyzedBy",workerId);
        m.remove("biasClaimInputHash");m.remove("biasAnalysisError");
        m.remove("biasAssignedWorker");m.remove("biasAnalysisLeaseUntil");
        persistQuiet();emit("story",publicStory(m));
    }

    public synchronized void politicalAnalysisFail(String storyId,String error,String workerId){
        Map<String,Object>m=stories.get(storyId);
        if(m==null||!"ANALYZING".equals(m.get("biasAnalysisStatus"))
                ||!workerId.equals(String.valueOf(m.getOrDefault("biasAssignedWorker",""))))return;
        // A scan can update RSS content while the worker is fetching or analyzing.
        // The stale worker's eventual failure must not suppress analysis of that newer text.
        if(!Objects.equals(m.get("biasClaimInputHash"),m.get("biasAnalysisInputHash"))){
            m.put("biasAnalysisStatus","QUEUED");
            m.put("biasAnalysisQueuedAt",Instant.now().toString());
            m.put("biasAnalysisError","Old analysis superseded by updated article content");
            m.remove("biasAssignedWorker");m.remove("biasAnalysisLeaseUntil");
            m.remove("biasClaimInputHash");
            persistQuiet();emit("story",publicStory(m));
            return;
        }
        politicalAnalysisFail(storyId,error);
    }

    public synchronized void politicalAnalysisFail(String storyId,String error){
        Map<String,Object>m=requireStory(storyId);
        m.put("biasAnalysisStatus","FAILED");m.put("biasAnalysisError",safe(error));m.put("biasAnalysisFailedAt",Instant.now().toString());
        if(ProductionMode.fromPersisted(m.get("productionMode"))==ProductionMode.FRAMING_EXPOSURE&&"QUEUED".equals(m.get("status"))){m.put("stage","WAITING_FOR_FRAMING_ANALYSIS");m.put("detail","Analysis failed. Retry analysis to continue.");}
        m.remove("biasAssignedWorker");m.remove("biasAnalysisLeaseUntil");m.remove("biasClaimInputHash");
        persistQuiet();emit("story",publicStory(m));
    }


    /**
     * FOUND-story meme discovery has a separate, bounded budget from ordinary video
     * WORTHY ranking. Fresh candidates get reserved capacity; older stories still
     * make progress and low-prefilter stories receive real exploration slots.
     */
    private void scheduleMemeAnalyses(){
        long pending=stories.values().stream().filter(x->Set.of("QUEUED","ANALYZING").contains(
                String.valueOf(x.get("memeAnalysisStatus")))).count();
        int budget=Math.min(memeMaxAnalysisPerScan,Math.max(0,memeMaxPending-(int)pending));
        if(budget<=0)return;
        Instant cutoff=Instant.now().minus(Duration.ofHours(memeRecentLookbackHours));
        List<Map<String,Object>>eligible=stories.values().stream()
                .filter(x->Set.of("NOT_SCORED","STALE").contains(String.valueOf(x.get("memeAnalysisStatus"))))
                .filter(x->x.get("candidate") instanceof Map<?,?>)
                .filter(x->x.get("sourceUrls") instanceof List<?> urls&&!urls.isEmpty())
                .toList();
        List<Map<String,Object>>recent=eligible.stream().filter(x->withinBoardAge(x,cutoff)).toList();
        List<Map<String,Object>>older=eligible.stream().filter(x->!withinBoardAge(x,cutoff)).toList();
        // Reserve backlog capacity when both pools are populated. Filling unused
        // capacity prevents slots going idle just because one lane is empty.
        int recentQuota=older.isEmpty()?budget:Math.min(budget,(int)Math.ceil(
                budget*memeRecentSharePercent/100.0));
        int selected=selectMemePool(recent,recentQuota);
        selected+=selectMemePool(older,budget-selected);
        if(selected<budget)selectMemePool(recent,budget-selected);
    }

    /**
     * Always sample below the cheap prefilter when available, even if the
     * high-priority list alone could exhaust the whole queue allocation.
     * Both selections are deterministic and exclude jobs just queued.
     */
    private int selectMemePool(List<Map<String,Object>>pool,int budget){
        if(budget<=0||pool.isEmpty())return 0;
        Comparator<Map<String,Object>>strong=Comparator
                .comparingInt((Map<String,Object>x)->integer(x.get("memePrefilterScore"))).reversed()
                .thenComparing(x->String.valueOf(x.getOrDefault("latestPublishedAt","")),Comparator.reverseOrder())
                .thenComparing(x->String.valueOf(x.get("id")));
        Comparator<Map<String,Object>>explore=Comparator
                .comparing((Map<String,Object>x)->String.valueOf(x.getOrDefault("latestPublishedAt","")),
                        Comparator.reverseOrder())
                .thenComparing(x->String.valueOf(x.get("id")));
        List<Map<String,Object>>high=pool.stream()
                .filter(x->integer(x.get("memePrefilterScore"))>=memePrefilterMinimum)
                .sorted(strong).toList();
        List<Map<String,Object>>low=pool.stream()
                .filter(x->integer(x.get("memePrefilterScore"))<memePrefilterMinimum)
                .sorted(explore).toList();
        int sample=low.isEmpty()||memeExplorationPercent==0?0:Math.min(budget,Math.max(1,
                (int)Math.ceil(budget*memeExplorationPercent/100.0)));
        int selected=0;
        for(Map<String,Object>m:high){
            if(selected>=budget-sample)break;
            queueMemeInternal(m);selected++;
        }
        int explored=0;
        for(Map<String,Object>m:low){
            if(explored>=sample)break;
            queueMemeInternal(m);explored++;selected++;
        }
        // Backfill any unused reserved slots without queuing a story twice.
        for(Map<String,Object>m:high){
            if(selected>=budget)break;
            if(!"QUEUED".equals(m.get("memeAnalysisStatus"))){
                queueMemeInternal(m);selected++;
            }
        }
        for(Map<String,Object>m:low){
            if(selected>=budget)break;
            if(!"QUEUED".equals(m.get("memeAnalysisStatus"))){
                queueMemeInternal(m);selected++;
            }
        }
        return selected;
    }
    private void queueMemeInternal(Map<String,Object>m){
        m.put("memeAnalysisStatus","QUEUED");
        m.put("memeAnalysisQueuedAt",Instant.now().toString());
        m.remove("memeAnalysisError");
        emit("story",publicStory(m));
    }
    public synchronized Map<String,Object> queueMemeAnalysis(String storyId,String operationId){
        if(!memeEnabled)throw new IllegalStateException("Meme analysis is disabled.");
        Map<String,Object>m=requireStory(storyId);
        if(!(m.get("candidate") instanceof Map<?,?>))throw new IllegalStateException("No source candidate");
        if(alreadyHandled(operationId,"meme-analyze:"+storyId))return publicStory(m);
        if("ANALYZING".equals(m.get("memeAnalysisStatus"))||"QUEUED".equals(m.get("memeAnalysisStatus")))
            return publicStory(m);
        m.put("memeAnalysisAttempts",0);m.remove("memeRetryNotBefore");
        queueMemeInternal(m);remember(operationId,"meme-analyze:"+storyId);
        persistRequired();return publicStory(m);
    }
    public synchronized Map<String,Object> memeDecision(String storyId,String decision,String operationId){
        Map<String,Object>m=requireStory(storyId);
        if(!Set.of("WORTH","NOT_WORTH","AUTO").contains(decision))
            throw new IllegalArgumentException("Unknown meme manual decision");
        if(alreadyHandled(operationId,"meme-decision:"+storyId+":"+decision))return publicStory(m);
        m.put("memeManualDecision",decision);
        remember(operationId,"meme-decision:"+storyId+":"+decision);
        persistRequired();emit("story",publicStory(m));return publicStory(m);
    }
    private Map<String,Object>claimMemeAnalysis(String workerId){
        if(!memeEnabled)return null;
        Map<String,Object>worker=workers.get(workerId);
        if(worker==null||!(worker.get("capabilities") instanceof List<?> capabilities)
                ||!capabilities.contains("meme_analysis_v1"))return null;
        Instant now=Instant.now();
        Comparator<Map<String,Object>>oldestQueued=Comparator
                .comparing((Map<String,Object>x)->String.valueOf(x.getOrDefault("memeAnalysisQueuedAt","")))
                .thenComparing(x->String.valueOf(x.getOrDefault("id","")));
        List<Map<String,Object>>ready=stories.values().stream()
                .filter(x->"QUEUED".equals(x.get("memeAnalysisStatus")))
                .filter(x->x.get("candidate") instanceof Map<?,?>)
                .filter(x->{try{String at=String.valueOf(x.getOrDefault("memeRetryNotBefore",""));
                    return at.isBlank()||!Instant.parse(at).isAfter(now);}catch(Exception e){return true;}})
                .sorted(oldestQueued).toList();
        Instant recentCutoff=now.minus(Duration.ofHours(memeRecentLookbackHours));
        Optional<Map<String,Object>>fresh=ready.stream()
                .filter(x->withinBoardAge(x,recentCutoff)).findFirst();
        Optional<Map<String,Object>>older=ready.stream()
                .filter(x->!withinBoardAge(x,recentCutoff)).findFirst();
        // Existing older queued work should not block newly discovered stories.
        // After four fresh claims, reserve an older claim to prevent starvation.
        boolean takeOlder=older.isPresent()&&(fresh.isEmpty()||recentMemeClaimsSinceOlder>=4);
        Map<String,Object>m=takeOlder?older.orElseThrow():fresh.orElseGet(()->older.orElse(null));
        if(m==null)return null;
        if(takeOlder)recentMemeClaimsSinceOlder=0;
        else recentMemeClaimsSinceOlder=Math.min(4,recentMemeClaimsSinceOlder+1);
        String claim=UUID.randomUUID().toString();
        m.put("memeAnalysisStatus","ANALYZING");m.put("memeAssignedWorker",workerId);
        m.put("memeAnalysisClaimId",claim);
        m.put("memeClaimInputHash",m.get("memeAnalysisInputHash"));
        m.put("memeAnalysisAttempts",integer(m.get("memeAnalysisAttempts"))+1);
        m.put("memeAnalysisStartedAt",now.toString());
        m.put("memeAnalysisLeaseUntil",now.plusSeconds(leaseSeconds).toString());
        m.remove("memeRetryNotBefore");m.remove("memeAnalysisError");
        persistRequired();emit("story",publicStory(m));
        Map<String,Object>job=new LinkedHashMap<>();
        job.put("jobType","MEME_ANALYSIS");job.put("jobId",m.get("id"));
        job.put("candidate",m.get("candidate"));job.put("topic",m.get("topic"));
        job.put("claimId",claim);job.put("leaseSeconds",leaseSeconds);
        job.put("analysisInputFingerprint",m.get("memeClaimInputHash"));
        return job;
    }
    public synchronized void memeAnalysisComplete(String storyId,Map<String,Object>result,
            String workerId,String claimId,String claimedHash,NewsPipeline.Candidate prepared){
        Map<String,Object>m=requireStory(storyId);
        if("COMPLETE".equals(m.get("memeAnalysisStatus"))
                &&claimId.equals(m.get("memeLastClaimId"))&&claimedHash.equals(m.get("memeLastClaimHash")))
            return; // idempotent acknowledgement
        verifyMemeClaim(m,workerId,claimId,claimedHash);
        if(!(m.get("candidate") instanceof Map<?,?>))throw new IllegalStateException("Missing meme source candidate");
        NewsPipeline.Candidate existing=NewsPipeline.Candidate.fromMap(Json.object(m.get("candidate")));
        StoryCluster before=existing.cluster(),after=prepared.cluster();
        if(!before.id.equals(after.id)||!before.topic.equals(after.topic)
                ||!before.fingerprint.equals(after.fingerprint)
                ||before.articles.size()!=after.articles.size())
            throw new IllegalStateException("STALE_MEME_ANALYSIS: Story identity changed during enrichment");
        for(int i=0;i<before.articles.size();i++){
            Article old=before.articles.get(i),next=after.articles.get(i);
            Map<String,Object>a=new LinkedHashMap<>(old.toMap()),b=new LinkedHashMap<>(next.toMap());
            a.remove("bodyText");b.remove("bodyText");
            if(!a.equals(b)||(!old.bodyText().isBlank()&&!old.bodyText().equals(next.bodyText())))
                throw new IllegalStateException("STALE_MEME_ANALYSIS: Article identity or original text changed");
        }
        String actual=MemeWorthinessAnalyzer.fingerprint(after);
        MemeWorthinessAnalyzer.validateResult(result,storyId,actual);
        m.put("candidate",prepared.toMap());
        m.put("memeAnalysisInputHash",actual);
        m.put("memeAnalysis",deepCopyMap(result));
        m.put("memeScore",result.get("memeScore"));
        m.put("memeConfidence",result.get("confidence"));
        m.put("memeClassification",result.get("classification"));
        m.put("memeAnalyzedAt",result.get("analyzedAt"));
        m.put("memeAnalyzedInputHash",actual);
        m.put("memeAnalysisStatus","COMPLETE");m.put("memeLastClaimId",claimId);
        m.put("memeLastClaimHash",claimedHash);
        clearMemeClaim(m);m.remove("memeAnalysisError");
        persistQuiet();emit("story",publicStory(m));
    }
    private static void verifyMemeClaim(Map<String,Object>m,String worker,String token,String hash){
        if(!"ANALYZING".equals(m.get("memeAnalysisStatus"))||token==null||token.isBlank()
                ||!token.equals(m.get("memeAnalysisClaimId"))||!worker.equals(m.get("memeAssignedWorker"))
                ||hash==null||hash.isBlank()||!hash.equals(m.get("memeClaimInputHash"))
                ||!hash.equals(m.get("memeAnalysisInputHash")))
            throw new IllegalStateException("STALE_MEME_ANALYSIS: Claim or input changed");
    }
    private static void clearMemeClaim(Map<String,Object>m){
        for(String key:List.of("memeAssignedWorker","memeAnalysisClaimId","memeClaimInputHash","memeAnalysisLeaseUntil"))
            m.remove(key);
    }
    public synchronized void memeAnalysisFail(String storyId,String error,String workerId,String claimId,String claimedHash){
        Map<String,Object>m=requireStory(storyId);
        if("FAILED".equals(m.get("memeAnalysisStatus"))&&claimId.equals(m.get("memeLastClaimId")))return;
        verifyMemeClaim(m,workerId,claimId,claimedHash);
        m.put("memeAnalysisError",safe(error));m.put("memeAnalysisFailedAt",Instant.now().toString());
        m.put("memeLastClaimId",claimId);m.put("memeLastClaimHash",claimedHash);
        boolean retry=integer(m.get("memeAnalysisAttempts"))<=memeMaxRetries;
        m.put("memeAnalysisStatus",retry?"QUEUED":"FAILED");
        if(retry)m.put("memeRetryNotBefore",Instant.now()
                .plusSeconds(20L*integer(m.get("memeAnalysisAttempts"))).toString());
        clearMemeClaim(m);persistRequired();emit("story",publicStory(m));
    }
    private int recoverExpiredMemeLeases(boolean announce){
        int count=0;
        for(Map<String,Object>m:stories.values()){
            if(!"ANALYZING".equals(m.get("memeAnalysisStatus")))continue;
            boolean expired;
            try{expired=!Instant.parse(String.valueOf(m.get("memeAnalysisLeaseUntil"))).isAfter(Instant.now());}
            catch(Exception e){expired=true;}
            if(!expired)continue;
            m.put("memeAnalysisError","Meme analysis worker lease expired.");
            boolean retry=integer(m.get("memeAnalysisAttempts"))<=memeMaxRetries;
            m.put("memeAnalysisStatus",retry?"QUEUED":"FAILED");
            if(retry)m.put("memeRetryNotBefore",Instant.now().plusSeconds(20).toString());
            clearMemeClaim(m);count++;
            if(announce)emit("story",publicStory(m));
        }
        return count;
    }

    public synchronized void maintenance(){
        int recovered=recoverExpiredLeases(true)+recoverExpiredBiasLeases(true)+recoverExpiredMemeLeases(true);
        if(recovered>0)persistRequired();
    }


    /**
     * Strict network fencing. Legacy local overloads remain for existing in-process
     * fixtures, but every HTTP callback must use this exact worker and claim.
     */
    public synchronized void requireActiveClaim(String jobId,String workerId,String claimId){
        Map<String,Object>m=requireStory(jobId);
        if(!activeLease(m,workerId,claimId))
            throw new IllegalStateException("WORKER_LEASE_EXPIRED: inactive, expired or superseded claim");
    }
    private static boolean activeLease(Map<String,Object>m,String workerId,String claimId){
        if(workerId==null||workerId.isBlank()||claimId==null||claimId.isBlank()
                ||!"PRODUCING".equals(m.get("status"))
                ||!workerId.equals(m.get("assignedWorker"))||!claimId.equals(m.get("claimId")))
            return false;
        try{return Instant.parse(String.valueOf(m.get("leaseUntil"))).isAfter(Instant.now());}
        catch(Exception invalid){return false;}
    }
    private static boolean completedIdentity(Map<String,Object>m,String workerId,String claimId,
            String epoch,String sha){
        return workerId!=null&&!workerId.isBlank()&&claimId!=null&&!claimId.isBlank()
                &&epoch!=null&&!epoch.isBlank()&&sha!=null&&!sha.isBlank()
                &&workerId.equals(m.get("lastCompletedWorkerId"))
                &&claimId.equals(m.get("lastCompletedClaimId"))
                &&epoch.equals(m.get("lastCompletedEpoch"))
                &&epoch.equals(m.get("productionEpoch"))
                &&sha.equals(m.get("lastCompletedSha256"))
                &&("COMPLETE".equals(m.get("status"))
                    ||("QUEUED".equals(m.get("status"))
                        &&"FRAMING_QUEUED".equals(m.get("pairedVideoState"))));
    }
    private static boolean validHash(String sha){return sha!=null&&sha.matches("[0-9a-f]{64}");}
    public synchronized Map<String,Object> authorizeVideoTransfer(String jobId,String workerId,
            String claimId,String epoch,String sha){
        if(!validHash(sha))throw new IllegalArgumentException("Invalid approved media SHA-256");
        Map<String,Object>m=requireStory(jobId);
        if(completedIdentity(m,workerId,claimId,epoch,sha)){
            String versionId=String.valueOf(m.getOrDefault("lastCompletedVersionId",""));
            Map<String,Object>v=videos.get(versionId);
            if(v==null)throw new IllegalStateException("Completed upload archive is missing");
            if(stateDirty)persistRequired();
            try{
                Path existing=Path.of(String.valueOf(v.get("path")));
                if(!Files.isRegularFile(existing)||!sha.equals(ContentSafetyService.hash(existing)))
                    throw new IllegalStateException("Previously approved media is missing or has changed");
            }catch(Exception invalid){throw new IllegalStateException("Approved upload cannot be replayed",invalid);}
            return Map.of("completed",true,"filename",String.valueOf(v.getOrDefault("filename","")),
                    "bytes",integer(v.get("bytes")));
        }
        requireActiveClaim(jobId,workerId,claimId);
        if(Boolean.FALSE.equals(m.get("claimContentSafetyScanningEnabled")))throw new IllegalStateException("CONTENT_SAFETY: local draft cannot be uploaded");
        if(!epoch.equals(String.valueOf(m.getOrDefault("productionEpoch",""))))
            throw new IllegalStateException("WORKER_LEASE_EXPIRED: production epoch mismatch");
        if(claimId.equals(m.get("uploadedClaimId"))
                &&epoch.equals(m.get("uploadedEpoch"))
                &&m.get("uploadedSha256")!=null&&!sha.equals(m.get("uploadedSha256")))
            throw new IllegalStateException("An active claim cannot change its uploaded media identity");
        return Map.of("completed",false);
    }
    /** Persist the approved-media identity before acknowledging a transfer. */
    public synchronized Map<String,Object> recordVideoTransfer(String jobId,Path path,
            String workerId,String claimId,String epoch,String sha,long bytes){
        Map<String,Object>authorization=authorizeVideoTransfer(jobId,workerId,claimId,epoch,sha);
        if(Boolean.TRUE.equals(authorization.get("completed")))return authorization;
        Map<String,Object>m=requireStory(jobId);
        if(m.get("uploadedSha256")!=null&&claimId.equals(m.get("uploadedClaimId"))
                &&epoch.equals(m.get("uploadedEpoch"))&&sha.equals(m.get("uploadedSha256"))){
            Path previous=Path.of(String.valueOf(m.get("serverVideo")));
            if(!previous.equals(path)||!Files.isRegularFile(previous))
                throw new IllegalStateException("Upload identity points to a missing or different file");
            return Map.of("completed",false,"filename",String.valueOf(m.get("videoFilename")),
                    "bytes",integer(m.get("videoBytes")));
        }
        m.put("uploadedSha256",sha);m.put("uploadedEpoch",epoch);m.put("uploadedClaimId",claimId);
        videoUploaded(jobId,path,path.getFileName().toString(),bytes,workerId,claimId);
        persistRequired();
        return Map.of("completed",false,"filename",path.getFileName().toString(),"bytes",bytes);
    }
    /**
     * Read-only preflight for controller-owned approval. Returns null only for an
     * already committed, identical completion acknowledgement. A scanner must
     * never be run against worker-supplied paths.
     */
    public synchronized Path pendingMediaForControllerApproval(String jobId,Map<String,Object>metadata){
        Map<String,Object>m=requireStory(jobId);
        if(!(metadata.get("sidecar") instanceof Map<?,?>sidecar)
                ||!(Json.object(sidecar).get("contentSafety") instanceof Map<?,?>raw))
            throw new IllegalStateException("CONTENT_SAFETY: missing worker media identity");
        String sha=String.valueOf(Json.object(raw).getOrDefault("videoSha256",""));
        String worker=String.valueOf(metadata.getOrDefault("workerId",""));
        String claim=String.valueOf(metadata.getOrDefault("claimId",""));
        String epoch=String.valueOf(metadata.getOrDefault("productionEpoch",""));
        if(!validHash(sha))
            throw new IllegalStateException("CONTENT_SAFETY: invalid media identity");
        if(completedIdentity(m,worker,claim,epoch,sha))return null;
        requireActiveClaim(jobId,worker,claim);
        if(Boolean.FALSE.equals(m.get("claimContentSafetyScanningEnabled")))throw new IllegalStateException("CONTENT_SAFETY: local draft cannot be approved via completion");
        if(!epoch.equals(String.valueOf(m.getOrDefault("productionEpoch","")))
                ||!sha.equals(m.get("uploadedSha256"))
                ||!claim.equals(m.get("uploadedClaimId"))
                ||!epoch.equals(m.get("uploadedEpoch")))
            throw new IllegalStateException("CONTENT_SAFETY: upload and active claim differ");
        Object saved=m.get("serverVideo");
        if(saved==null)throw new IllegalStateException("CONTENT_SAFETY: uploaded media missing");
        Path file=Path.of(String.valueOf(saved));
        if(Files.isSymbolicLink(file)||!Files.isRegularFile(file))
            throw new IllegalStateException("CONTENT_SAFETY: uploaded media missing or linked");
        return file;
    }

    private static String titledMediaName(Map<String,Object>m,String jobId,String epoch,String sha,boolean draft){
        String stem=autonewsroller.util.FileNames.safe(String.valueOf(m.getOrDefault("topic","news_video")));
        if(stem.length()>48)stem=stem.substring(0,48);
        String identity=autonewsroller.util.Hashing.sha256(jobId+"|"+epoch+"|"+sha).substring(0,32);
        return (draft?"NOT_SCANNED_":"")+stem+"_"+identity+".mp4";
    }
    public synchronized String titledVideoName(String jobId,String epoch,String sha){
        Map<String,Object>m=requireStory(jobId);
        if(epoch.equals(m.get("uploadedEpoch"))&&sha.equals(m.get("uploadedSha256"))&&m.get("videoFilename") instanceof String name&&!name.isBlank())
            return name;
        return titledMediaName(m,jobId,epoch,sha,false);
    }
    /** Hosted drafts are isolated and never approved or served by /videos. */
    public synchronized Map<String,Object> authorizeHostedDraft(String jobId,String worker,String claim,String epoch,String sha){
        if(!validHash(sha))throw new IllegalArgumentException("Invalid draft SHA-256");
        Map<String,Object>m=requireStory(jobId);
        if(m.get("localDraft") instanceof Map<?,?> previous&&claim.equals(previous.get("claimId"))
                &&worker.equals(previous.get("workerId"))&&epoch.equals(previous.get("productionEpoch"))
                &&sha.equals(previous.get("videoSha256"))&&previous.get("hostPath") instanceof String path){
            if(stateDirty)persistRequired();
            return Map.of("completed",true,"filename",Path.of(path).getFileName().toString(),"hostPath",path);
        }
        requireActiveClaim(jobId,worker,claim);
        if(!Boolean.FALSE.equals(m.get("claimContentSafetyScanningEnabled"))||!epoch.equals(m.get("productionEpoch")))
            throw new IllegalStateException("Hosted draft requires a matching local-only claim");
        return Map.of("completed",false,"filename",titledMediaName(m,jobId,epoch,sha,true));
    }
    public synchronized Map<String,Object> recordHostedDraft(String jobId,String worker,String claim,String epoch,String sha,Path hostPath){
        Map<String,Object>auth=authorizeHostedDraft(jobId,worker,claim,epoch,sha);
        if(Boolean.TRUE.equals(auth.get("completed")))return auth;
        if(!hostPath.getFileName().toString().equals(auth.get("filename")))throw new IllegalStateException("Draft filename identity changed");
        completeLocalDraft(jobId,Map.of("workerId",worker,"claimId",claim,"productionEpoch",epoch,
                "videoSha256",sha,"localPath","Worker copy retained"),hostPath);
        return Map.of("completed",true,"filename",hostPath.getFileName().toString(),"hostPath",hostPath.toString());
    }
    /** Legacy worker metadata only, not an approval. */
    public synchronized boolean completeLocalDraft(String jobId,Map<String,Object>metadata){
        return completeLocalDraft(jobId,metadata,null);
    }
    private boolean completeLocalDraft(String jobId,Map<String,Object>metadata,Path hostPath){
        Map<String,Object>m=requireStory(jobId);
        String worker=String.valueOf(metadata.getOrDefault("workerId",""));
        String claim=String.valueOf(metadata.getOrDefault("claimId",""));
        String epoch=String.valueOf(metadata.getOrDefault("productionEpoch",""));
        String hash=String.valueOf(metadata.getOrDefault("videoSha256",""));
        String path=String.valueOf(metadata.getOrDefault("localPath",""));
        if(path.isBlank()||!validHash(hash))throw new IllegalArgumentException("Local draft path and SHA-256 required");
        if(m.get("localDraft") instanceof Map<?,?> previous
                &&!claim.isBlank()&&claim.equals(previous.get("claimId"))&&worker.equals(previous.get("workerId"))
                &&epoch.equals(previous.get("productionEpoch"))&&hash.equals(previous.get("videoSha256"))
                &&path.equals(previous.get("localPath"))){
            if(stateDirty)persistRequired();return false;
        }
        requireActiveClaim(jobId,worker,claim);
        if(!Boolean.FALSE.equals(m.get("claimContentSafetyScanningEnabled"))||!epoch.equals(m.get("productionEpoch")))
            throw new IllegalStateException("Local draft completion requires a matching local-only claim");
        Map<String,Object>draft=new LinkedHashMap<>(Map.of("status","NOT_SCANNED","workerId",worker,
                "claimId",claim,"productionEpoch",epoch,"videoSha256",hash,"localPath",path,
                "productionMode",String.valueOf(m.get("productionMode")),"completedAt",Instant.now().toString()));
        if(hostPath!=null)draft.put("hostPath",hostPath.toString());
        m.put("localDraft",draft);m.put("status","HOLD");m.put("stage","NOT_SCANNED");
        if(!m.containsKey("currentVideoVersionId"))m.put("safetyStatus","NOT_SCANNED");
        m.put("progress",100);m.put("decision","HOLD");m.put("detail",hostPath==null?"NOT SCANNED — LOCAL OUTPUT ONLY":"NOT SCANNED — HOST DRAFT STORAGE");
        m.remove("error");m.remove("assignedWorker");clearLease(m);
        appendProductionAttempt(m,Instant.now(),Map.of("event","LOCAL_DRAFT_COMPLETE","safetyStatus","NOT_SCANNED"));
        persistRequired();emit("story",publicStory(m));return true;
    }
    public synchronized boolean completeAuthorized(String jobId,Map<String,Object>metadata){
        Map<String,Object>m=requireStory(jobId);
        String workerId=String.valueOf(metadata.getOrDefault("workerId",""));
        String claimId=String.valueOf(metadata.getOrDefault("claimId",""));
        String epoch=String.valueOf(metadata.getOrDefault("productionEpoch",""));
        boolean dry=Boolean.TRUE.equals(metadata.get("dryRun"));
        String sha="";
        if(!dry&&metadata.get("sidecar") instanceof Map<?,?>sidecar){
            Object audit=Json.object(sidecar).get("contentSafety");
            if(audit instanceof Map<?,?>manifest)
                sha=String.valueOf(Json.object(manifest).getOrDefault("videoSha256",""));
        }
        if(completedIdentity(m,workerId,claimId,epoch,sha)){
            if(stateDirty)persistRequired();
            return false;
        }
        requireActiveClaim(jobId,workerId,claimId);
        if(Boolean.FALSE.equals(m.get("claimContentSafetyScanningEnabled")))throw new IllegalStateException("CONTENT_SAFETY: local draft cannot complete as an export");
        if(!epoch.equals(String.valueOf(m.getOrDefault("productionEpoch",""))))
            throw new IllegalStateException("WORKER_LEASE_EXPIRED: production epoch mismatch");
        if(!dry&&(!validHash(sha)||!sha.equals(m.get("uploadedSha256"))
                ||!epoch.equals(m.get("uploadedEpoch"))||!claimId.equals(m.get("uploadedClaimId"))))
            throw new IllegalStateException("CONTENT_SAFETY: completion does not match the durable approved upload");
        complete(jobId,metadata);
        return true;
    }
    /** Get only the provenance stored by a previously committed completion. */
    public synchronized Map<String,Object> committedOutput(String jobId,Map<String,Object>metadata){
        Map<String,Object>m=requireStory(jobId);
        String sha="";
        if(metadata.get("sidecar") instanceof Map<?,?>sidecar
                &&Json.object(sidecar).get("contentSafety") instanceof Map<?,?>audit)
            sha=String.valueOf(Json.object(audit).getOrDefault("videoSha256",""));
        if(!completedIdentity(m,String.valueOf(metadata.getOrDefault("workerId","")),
                String.valueOf(metadata.getOrDefault("claimId","")),
                String.valueOf(metadata.getOrDefault("productionEpoch","")),sha))
            throw new IllegalStateException("Completed output identity mismatch");
        Map<String,Object>v=videos.get(String.valueOf(m.get("lastCompletedVersionId")));
        if(v==null||!(v.get("metadata") instanceof Map<?,?>saved))
            throw new IllegalStateException("Completed video archive is missing");
        Object sidecar=Json.object(saved).get("sidecar");
        if(!(sidecar instanceof Map<?,?>))
            throw new IllegalStateException("Completed video provenance is missing");
        return Map.of("filename",String.valueOf(v.get("filename")),
                "path",String.valueOf(v.get("path")),"sidecar",Json.object(sidecar));
    }

    /** Read or explicitly rebuild posting metadata from immutable version-specific evidence only. */
    public synchronized Map<String,Object> socialPosting(String versionId,boolean regenerate,autonewsroller.config.NewsConfig cfg){
        Map<String,Object> v=videos.get(versionId);
        if(v==null)throw new IllegalArgumentException("Unknown video version");
        Map<String,Object> metadata=v.get("metadata") instanceof Map<?,?>?new LinkedHashMap<>(Json.object(v.get("metadata"))):new LinkedHashMap<>();
        Map<String,Object> sidecar=metadata.get("sidecar") instanceof Map<?,?>?new LinkedHashMap<>(Json.object(metadata.get("sidecar"))):new LinkedHashMap<>();
        Object existing=sidecar.get("socialPostMetadata");
        if(!regenerate&&existing instanceof Map<?,?>)return deepCopyMap(Json.object(existing));
        Map<String,Object> result=autonewsroller.posting.SocialPostMetadata.build(sidecar,cfg);
        if(regenerate){
            sidecar.put("socialPostMetadata",result);metadata.put("sidecar",sidecar);
            Object previous=v.put("metadata",metadata);
            try{persistRequired();}catch(RuntimeException e){if(previous==null)v.remove("metadata");else v.put("metadata",previous);throw e;}
        }
        return deepCopyMap(result);
    }
    /** Explicit maintenance only. GET previews; POST persists missing packages. */
    public synchronized Map<String,Object> socialPostingBackfill(boolean apply,autonewsroller.config.NewsConfig cfg){
        int complete=0,incomplete=0,skipped=0;
        for(var entry:videos.entrySet()){
            Map<String,Object> v=entry.getValue();
            Map<String,Object> m=v.get("metadata") instanceof Map<?,?>?Json.object(v.get("metadata")):Map.of();
            Map<String,Object> s=m.get("sidecar") instanceof Map<?,?>?Json.object(m.get("sidecar")):Map.of();
            if(s.get("socialPostMetadata") instanceof Map<?,?>){skipped++;continue;}
            Map<String,Object> result=socialPosting(entry.getKey(),apply,cfg);
            if("COMPLETE".equals(result.get("citationStatus")))complete++;else incomplete++;
        }
        return Map.of("dryRun",!apply,"complete",complete,"incomplete",incomplete,"skipped",skipped);
    }

    public synchronized void videoUploaded(String jobId,Path path,String filename,long bytes){videoUploaded(jobId,path,filename,bytes,"","");}
    public synchronized void videoUploaded(String jobId,Path path,String filename,long bytes,String workerId){videoUploaded(jobId,path,filename,bytes,workerId,"");}
    public synchronized void videoUploaded(String jobId,Path path,String filename,long bytes,String workerId,String claimId){
        Map<String,Object>m=requireStory(jobId);
        if(!workerOwnsActiveJob(m,workerId,claimId))throw new IllegalStateException("Video arrived from an inactive or superseded worker claim.");
        m.put("serverVideo",path.toString());m.put("videoFilename",filename);m.put("videoBytes",bytes);m.put("stage","UPLOAD");m.put("progress",99);
        emit("story",publicStory(m));
    }

    public synchronized void complete(String jobId,Map<String,Object>metadata){
        Map<String,Object>m=requireStory(jobId);
        // An acknowledged completion is immutable, including after a controller restart.
        if(metadata.get("sidecar") instanceof Map<?,?> sc
                &&Json.object(sc).get("contentSafety") instanceof Map<?,?> audit
                &&completedIdentity(m,String.valueOf(metadata.getOrDefault("workerId","")),
                    String.valueOf(metadata.getOrDefault("claimId","")),
                    String.valueOf(metadata.getOrDefault("productionEpoch","")),
                    String.valueOf(Json.object(audit).getOrDefault("videoSha256",""))))
            return;
        if(!workerOwnsActiveJob(m,String.valueOf(metadata.getOrDefault("workerId","")),
                String.valueOf(metadata.getOrDefault("claimId",""))))
            throw new IllegalStateException("Completion rejected: inactive or superseded worker claim.");
        ProductionMode completedMode=ProductionMode.fromPersisted(m.get("productionMode"));
        if(metadata.get("sidecar") instanceof Map<?,?> sidecarMode){
            String declared=String.valueOf(Json.object(sidecarMode).getOrDefault("productionMode","STANDARD"));
            if(!completedMode.name().equals(declared))throw new IllegalStateException("Completion mode mismatch: "+declared);
        }else if(completedMode!=ProductionMode.STANDARD)
            throw new IllegalStateException("Experimental video requires a provenance sidecar.");
        boolean dryRun=Boolean.TRUE.equals(metadata.get("dryRun"));
        boolean scanEnabled=!Boolean.FALSE.equals(m.get("claimAutomaticSafetyScanningEnabled"));
        Map<String,Object>manifest=Map.of();
        if(!dryRun){
            if(!(metadata.get("sidecar") instanceof Map<?,?>))
                throw new IllegalStateException("CONTENT_SAFETY: worker completion lacks a provenance sidecar");
            Map<String,Object>sidecar=Json.object(metadata.get("sidecar"));
            if(!(sidecar.get("contentSafety") instanceof Map<?,?>))
                throw new IllegalStateException("CONTENT_SAFETY: missing approval manifest (old worker or unverified output)");
            manifest=Json.object(sidecar.get("contentSafety"));
            try{
                Object serverVideo=m.get("serverVideo");
                if(serverVideo==null)throw new IllegalStateException("Video upload missing");
                if(scanEnabled)ContentSafetyService.verify(Path.of(String.valueOf(serverVideo)),manifest,false);
                else ContentSafetyService.verifyUnscanned(Path.of(String.valueOf(serverVideo)),manifest,"CONTROLLER_UNSCANNED_ARCHIVE");
            }catch(Exception invalid){
                throw new IllegalStateException("CONTENT_SAFETY: uploaded video not approved: "+invalid.getMessage(),invalid);
            }
        }
        int version=nextVideoVersion(jobId);
        String versionId=videoVersionId(jobId,version);
        m.put("status","COMPLETE");m.put("stage","COMPLETE");m.put("progress",100);clearLease(m);m.put("completedAt",Instant.now().toString());m.put("result",new LinkedHashMap<>(metadata));m.remove("error");
        m.put("videoVersion",version);m.put("currentVideoVersionId",versionId);
        m.put("safetyStatus",dryRun?"NOT_PUBLISHABLE_DRY_RUN":scanEnabled?"APPROVED_FOR_EXPORT":"NOT_SCANNED");
        m.put("safetyPolicyVersion",ContentSafetyService.POLICY);
        clearCurrentPublicationState(m);m.put("uploaded",false);m.put("scrapped",false);
        Object sidecarObj=metadata.get("sidecar");
        if(sidecarObj instanceof Map<?,?>){
            Map<String,Object>sidecar=Json.object(sidecarObj);
            m.put("ttsEngine",String.valueOf(sidecar.getOrDefault("ttsEngineActuallyUsed",m.getOrDefault("ttsEngine","unknown"))));
            m.put("ttsVoice",String.valueOf(sidecar.getOrDefault("voice",m.getOrDefault("ttsVoice",""))));
            String checkpoint=String.valueOf(sidecar.getOrDefault("comfyCheckpoint",""));
            if(!checkpoint.isBlank()&&!checkpoint.equals("null"))m.put("comfyCheckpoint",checkpoint);
            int comfyImages=0,proceduralImages=0;
            Object images=sidecar.get("imageSources");
            if(images instanceof List<?>list){
                for(Object image:list){
                    if(!(image instanceof Map<?,?>))continue;
                    String type=String.valueOf(Json.object(image).getOrDefault("type",""));
                    if("comfyui-generated".equals(type)||"comfyui-generated-ai-illustration".equals(type))comfyImages++;
                    if("procedural-card".equals(type))proceduralImages++;
                }
            }
            m.put("comfyImages",comfyImages);m.put("proceduralImages",proceduralImages);
            m.put("visualMode",comfyImages>0?"ComfyUI + procedural cards":"Procedural cards");
        }
        for(Map<String,Object>existing:videos.values())if(jobId.equals(String.valueOf(existing.get("storyId"))))existing.put("current",false);
        Map<String,Object>v=new LinkedHashMap<>();v.put("versionId",versionId);v.put("productionMode",completedMode.name());v.put("storyId",jobId);v.put("jobId",jobId);v.put("version",version);v.put("current",true);v.put("topic",m.get("topic"));v.put("filename",m.getOrDefault("videoFilename",""));v.put("path",m.getOrDefault("serverVideo",""));v.put("completedAt",m.get("completedAt"));v.put("ttsEngine",m.getOrDefault("ttsEngine","unknown"));v.put("ttsVoice",m.getOrDefault("ttsVoice",""));v.put("visualMode",m.getOrDefault("visualMode","unknown"));v.put("comfyCheckpoint",m.getOrDefault("comfyCheckpoint",""));v.put("comfyImages",m.getOrDefault("comfyImages",0));v.put("metadata",new LinkedHashMap<>(metadata));
        v.put("safetyStatus",dryRun?"NOT_PUBLISHABLE_DRY_RUN":scanEnabled?"APPROVED_FOR_EXPORT":"NOT_SCANNED");
        v.put("safetyPolicyVersion",ContentSafetyService.POLICY);
        v.put("safetyManifest",manifest);
        v.put("contentSafetyScanningEnabled",scanEnabled);
        v.put("imageSafetyScanningEnabled",!Boolean.FALSE.equals(m.get("claimImageSafetyScanningEnabled")));
        v.put("bytes",m.getOrDefault("videoBytes",0));
        copyPublicationState(m,v);videos.put(versionId,v);
        // Keep the last committed output separate from the current temporary claim.
        // This survives both restart and optional STANDARD/FRAMING handoff.
        if(!String.valueOf(metadata.getOrDefault("claimId","")).isBlank()){
            m.put("lastCompletedWorkerId",String.valueOf(metadata.getOrDefault("workerId","")));
            m.put("lastCompletedClaimId",String.valueOf(metadata.get("claimId")));
            m.put("lastCompletedEpoch",String.valueOf(m.getOrDefault("productionEpoch","")));
            m.put("lastCompletedSha256",String.valueOf(manifest.getOrDefault("videoSha256","")));
            m.put("lastCompletedVersionId",versionId);
        }
        // Create the second job only AFTER the normal video has been fully recorded.
        // The standard version keeps its own id, path, metadata and uploaded flag.
        if(completedMode==ProductionMode.STANDARD&&pairFramingAfterStandard){
            queueFollowupFraming(m,versionId);
        }else if(completedMode==ProductionMode.FRAMING_EXPOSURE&&
                ("FRAMING_QUEUED".equals(m.get("pairedVideoState"))||
                 "FRAMING_PRODUCING".equals(m.get("pairedVideoState")))){
            m.put("pairedFramingVersionId",versionId);
            m.put("pairedVideoState","COMPLETE");
            m.put("detail","Both videos complete: original report and political framing review");
        }
        activatePendingMeme(m);
        // A completion must never be acknowledged before its archive is durable.
        persistRequired();emit("story",publicStory(m));emit("video",publicCopy(v));
    }

    /**
     * Durable sequential pair: never queue a review from an unsuccessful normal
     * render. Store the first version before clearing its current-media fields.
     */
    private void queueFollowupFraming(Map<String,Object>m,String standardVersionId){
        m.put("pairedStandardVersionId",standardVersionId);
        m.remove("pairedFramingVersionId");
        m.put("manualFramingRequested",true);
        m.put("politicalCandidate",true); // user/auto request applies even to nonpolitical stories
        if(!(m.get("candidate") instanceof Map<?,?>)){
            m.put("pairedVideoState","FRAMING_SKIPPED");
            m.put("detail","Normal video complete; missing article evidence for follow-up");
            return;
        }
        NewsPipeline.Candidate candidate=NewsPipeline.Candidate.fromMap(Json.object(m.get("candidate")));
        if(candidate.cluster().articles.stream().noneMatch(a->
                !a.title().isBlank()&&!a.publisher().isBlank()&&!a.url().isBlank())){
            m.put("pairedVideoState","FRAMING_SKIPPED");
            m.put("detail","Normal video complete; source attribution is unavailable for follow-up");
            return;
        }
        m.put("pairedVideoState","FRAMING_QUEUED");
        m.put("productionMode",ProductionMode.FRAMING_EXPOSURE.name());
        m.put("status","QUEUED");
        m.put("progress",15);
        m.put("queuedAt",Instant.now().toString());
        m.put("updatedAt",Instant.now().toString());
        clearLease(m);resetFailureRetryState(m);
        // Reset the story's in-flight media result, never the archived version.
        clearCurrentMediaResult(m);clearCurrentPublicationState(m);
        String requested=String.valueOf(m.getOrDefault("biasAnalysisInputHash",""));
        String analyzed=String.valueOf(m.getOrDefault("framingInputHash",""));
        if(!"COMPLETE".equals(String.valueOf(m.get("biasAnalysisStatus")))
                ||requested.isBlank()||!requested.equals(analyzed)){
            if(!"ANALYZING".equals(String.valueOf(m.get("biasAnalysisStatus")))){
                m.put("biasAnalysisStatus","QUEUED");
                m.put("biasAnalysisQueuedAt",Instant.now().toString());
                m.remove("biasAnalysisError");
            }
            m.put("stage","WAITING_FOR_FRAMING_ANALYSIS");
            m.put("detail","Normal video archived; preparing the framing review");
        }else{
            m.put("stage","QUEUED");
            m.put("detail","Normal video archived; framing review ready for compatible worker");
        }
    }

    private void markStandardPairQueued(Map<String,Object>m){
        if(!pairFramingAfterStandard){
            // Preserve archived versions, but do not carry a previous pair request
            // into a newly requested STANDARD render.
            m.remove("pairedVideoState");
            m.remove("manualFramingRequested");
            return;
        }
        m.put("pairedVideoState","STANDARD_QUEUED");
        m.remove("pairedStandardVersionId");
        m.remove("pairedFramingVersionId");
    }

    public synchronized Map<String,Object> setUploadStatus(String storyId,boolean uploaded,String platform,String note){
        return setUploadStatus(storyId,"",uploaded,platform,note);
    }

    public synchronized Map<String,Object> setUploadStatus(String storyId,String versionId,boolean uploaded,String platform,String note){
        return setUploadStatus(storyId,versionId,uploaded,platform,note,"");
    }
    public synchronized Map<String,Object> setUploadStatus(String storyId,String versionId,boolean uploaded,String platform,String note,String operationId){
        return updateUploadRecord(storyId,versionId,uploaded,platform,note,operationId,false);
    }
    /** Record an upload that the operator already made outside this application.
     * This is not controller publication approval and cannot authorize export.
     */
    public synchronized Map<String,Object> recordExternalUpload(String storyId,String versionId,String platform,String note,String operationId){
        if(versionId==null||versionId.isBlank())throw new IllegalArgumentException("Exact video version required");
        return updateUploadRecord(storyId,versionId,true,platform,note,operationId,true);
    }
    private Map<String,Object> updateUploadRecord(String storyId,String versionId,boolean uploaded,String platform,String note,String operationId,boolean external){
        Map<String,Object>m=requireStory(storyId);
        String identity=(external?"external-upload:":"upload:")+storyId+":"+versionId+":"+uploaded+":"+safeText(platform,80)+":"+safeText(note,500);
        if(alreadyHandled(operationId,identity))return publicStory(m);
        Map<String,Object>v=resolveVideo(storyId,versionId);
        if(v==null)throw new IllegalStateException("No completed local video version is available.");
        if(external){
            if(!isUnscannedArchive(v)||currentReviewRecord(versionId)==null)
                throw new IllegalStateException("Only a current completed unscanned archive can be recorded as externally uploaded");
            try{ContentSafetyService.verifyUnscanned(Path.of(String.valueOf(v.get("path"))),Json.object(v.get("safetyManifest")),"CONTROLLER_UNSCANNED_ARCHIVE");}
            catch(Exception e){throw new IllegalStateException("Unscanned archive changed or missing",e);}
        }else if(uploaded){
            if(!"APPROVED_FOR_EXPORT".equals(v.getOrDefault("safetyStatus","NOT_SCANNED")))
                throw new IllegalStateException("CONTENT_SAFETY: historical or dry-run videos cannot be marked publishable");
            // Preserve historical versions, but do not treat legacy worker-only
            // evidence as an independent controller publication approval.
            if(!(v.get("safetyManifest") instanceof Map<?,?> approval)
                    ||!"CONTROLLER_INDEPENDENT_RESCAN".equals(
                            Json.object(approval).get("approvalOrigin")))
                throw new IllegalStateException("CONTENT_SAFETY: controller approval required before publication");
            try{
                ContentSafetyService.verify(Path.of(String.valueOf(v.get("path"))),
                        Json.object(v.get("safetyManifest")),false);
            }catch(Exception e){throw new IllegalStateException("CONTENT_SAFETY: video changed or approval invalid: "+e.getMessage(),e);}
        }
        if(uploaded&&Boolean.TRUE.equals(v.get("scrapped")))
            throw new IllegalStateException("A scrapped video cannot be marked uploaded until it is restored.");
        if(uploaded==Boolean.TRUE.equals(v.get("uploaded"))
                &&(!uploaded||(Objects.equals(safeText(platform,80),String.valueOf(v.getOrDefault("uploadedPlatform","")))
                &&Objects.equals(safeText(note,500),String.valueOf(v.getOrDefault("uploadNote",""))))))
            return publicStory(m);

        Instant now=Instant.now();
        String cleanPlatform=safeText(platform,80);
        String cleanNote=safeText(note,500);

        appendStateHistory(v,"uploadHistory",now,Map.of(
                "uploaded",uploaded,
                "platform",cleanPlatform,
                "note",cleanNote,
                "externalUploadRecord",external
        ));

        v.put("uploaded",uploaded);
        v.put("uploadUpdatedAt",now.toString());
        if(uploaded){
            v.put("uploadedAt",now.toString());
            if(cleanPlatform.isBlank())v.remove("uploadedPlatform");else v.put("uploadedPlatform",cleanPlatform);
            if(cleanNote.isBlank())v.remove("uploadNote");else v.put("uploadNote",cleanNote);
        }else{
            v.remove("uploadedAt");v.remove("uploadedPlatform");v.remove("uploadNote");
        }

        if(isCurrentVideo(m,v))copyPublicationState(v,m);

        remember(operationId,identity);persistRequired();
        Map<String,Object>pub=publicStory(m);emit("story",pub);emit("video",publicCopy(v));
        return pub;
    }

    public synchronized Map<String,Object> setScrapStatus(String storyId,String versionId,boolean scrapped,String reason){
        return setScrapStatus(storyId,versionId,scrapped,reason,"");
    }
    public synchronized Map<String,Object> setScrapStatus(String storyId,String versionId,boolean scrapped,String reason,String operationId){
        Map<String,Object>m=requireStory(storyId);
        String identity="scrap:"+storyId+":"+versionId+":"+scrapped+":"+safeText(reason,500);
        if(alreadyHandled(operationId,identity))return publicStory(m);
        Map<String,Object>v=resolveVideo(storyId,versionId);
        if(v==null)throw new IllegalStateException("No completed local video version is available.");
        if(scrapped==Boolean.TRUE.equals(v.get("scrapped")))return publicStory(m);

        Instant now=Instant.now();
        String cleanReason=safeText(reason,500);
        Map<String,Object>event=new LinkedHashMap<>();
        event.put("scrapped",scrapped);
        if(!cleanReason.isBlank())event.put("reason",cleanReason);
        appendStateHistory(v,"scrapHistory",now,event);

        v.put("scrapped",scrapped);
        v.put("scrapUpdatedAt",now.toString());
        if(scrapped){
            v.put("scrappedAt",now.toString());
            if(cleanReason.isBlank())v.remove("scrapReason");else v.put("scrapReason",cleanReason);
        }else{
            v.remove("scrappedAt");v.remove("scrapReason");
        }

        if(isCurrentVideo(m,v))copyPublicationState(v,m);

        remember(operationId,identity);persistRequired();
        Map<String,Object>pub=publicStory(m);emit("story",pub);emit("video",publicCopy(v));
        return pub;
    }

    public synchronized void fail(String jobId,String error){fail(jobId,error,"","");}
    public synchronized void fail(String jobId,String error,String workerId){fail(jobId,error,workerId,"");}
    public synchronized void fail(String jobId,String error,String workerId,String claimId){
        fail(jobId,error,workerId,claimId,"");
    }
    public synchronized void fail(String jobId,String error,String workerId,String claimId,String reportedCode){
        Map<String,Object>m=stories.get(jobId);
        if(m==null||!workerOwnsActiveJob(m,workerId,claimId))return;
        Instant now=Instant.now();
        int failures=integer(m.get("failureCount"))+1;
        String message=safe(error);
        String failedStage=String.valueOf(m.getOrDefault("stage","UNKNOWN"));
        String worker=String.valueOf(m.getOrDefault("assignedWorker","unknown"));
        FailurePolicy.Decision failure=FailurePolicy.fromCode(reportedCode,failedStage,message);
        String failureType=failure.code().name();
        m.put("failureCount",failures);
        m.put("lastFailure",message);
        m.put("lastFailedAt",now.toString());
        m.put("lastFailedStage",failedStage);
        m.put("failureType",failureType);
        m.put("failureRecoverable",failure.automaticRetry());
        m.put("recommendedAction",failure.action());
        m.put("lastAssignedWorker",worker);
        m.put("error",message);
        m.put("updatedAt",now.toString());
        appendProductionAttempt(m,now,Map.of(
                "event","FAILED",
                "attempt",Math.max(1,integer(m.get("claimCount"))),
                "worker",worker,
                "stage",failedStage,
                "failureType",failureType,
                "error",message
        ));
        m.remove("assignedWorker");m.remove("jobStartedAt");clearLease(m);

        // Deterministic evidence, JSON/validation exhaustion and stale snapshots cannot
        // be repaired by starting the entire video job repeatedly. Manual retry remains available.
        boolean nonTransient=!failure.automaticRetry()||nonTransientFailure(message);
        if(!nonTransient&&failures<=failureMaxRetries){
            // Bounded exponential backoff; a controller restart retains the deadline.
            long delay=Math.min(900L,(long)failureRetryDelaySeconds*(1L<<Math.min(10,Math.max(0,failures-1))));
            Instant retryAt=now.plusSeconds(delay);
            m.put("status","QUEUED");m.put("stage","QUEUED");m.put("progress",15);m.put("queuedAt",now.toString());
            m.put("retryNotBefore",retryAt.toString());
            // Do not show a prior failure as the error on a newly queued attempt.
            m.remove("error");
            m.put("detail","Production failed ("+failureType+"); automatic retry "+
                    failures+"/"+failureMaxRetries+" queued"+(delay>0?" in "+delay+"s":""));
        }else{
            m.put("status","FAILED");m.put("stage","FAILED");m.put("progress",0);m.remove("retryNotBefore");
            m.put("detail",nonTransient
                    ?"Automatic retry blocked ("+failureType+"): "+failure.action()
                    :"Production failed after "+failureMaxRetries+" automatic retries; manual action required");
            if(ProductionMode.fromPersisted(m.get("productionMode"))==ProductionMode.FRAMING_EXPOSURE&&
                    String.valueOf(m.getOrDefault("pairedVideoState","")).startsWith("FRAMING_"))
                m.put("pairedVideoState","FRAMING_FAILED");
            else if(ProductionMode.fromPersisted(m.get("productionMode"))==ProductionMode.STANDARD&&
                    String.valueOf(m.getOrDefault("pairedVideoState","")).startsWith("STANDARD_"))
                m.put("pairedVideoState","STANDARD_FAILED");
            activatePendingMeme(m);
        }
        persistRequired();emit("story",publicStory(m));
    }

    public synchronized Map<String,Object> storyDetail(String id){
        Map<String,Object>m=stories.get(id);return m==null?null:deepCopyMap(m);
    }

    public synchronized boolean imageSafetyScanningEnabled(){return automaticSafetyScanningEnabled;}
    public synchronized boolean automaticSafetyScanningEnabled(){return automaticSafetyScanningEnabled;}
    public synchronized boolean claimAutomaticSafetyScanningEnabled(String id){return !Boolean.FALSE.equals(requireStory(id).get("claimAutomaticSafetyScanningEnabled"));}
    /** The compatibility field means normal production routing, not detector execution. */
    public synchronized boolean contentSafetyScanningEnabled(){return true;}
    public synchronized Map<String,Object> setContentSafetyScanningEnabled(boolean enabled,String actor){
        return setAutomaticSafetyScanningEnabled(enabled,actor);
    }
    public synchronized Map<String,Object> setImageSafetyScanningEnabled(boolean enabled,String actor){
        return setAutomaticSafetyScanningEnabled(enabled,actor);
    }
    public synchronized Map<String,Object> setAutomaticSafetyScanningEnabled(boolean enabled,String actor){
        boolean previous=automaticSafetyScanningEnabled;
        if(previous==enabled)return Map.of("automaticSafetyScanningEnabled",enabled,"imageSafetyScanningEnabled",enabled,"contentSafetyScanningEnabled",true);
        Map<String,Object>event=Map.of("at",Instant.now().toString(),"actor",actor,"previous",previous,"enabled",enabled,"event","AUTOMATIC_SAFETY_SETTING_CHANGED");
        automaticSafetyScanningEnabled=enabled;safetySettingAudit.add(event);
        try{persistRequired();}catch(java.io.UncheckedIOException failure){
            automaticSafetyScanningEnabled=previous;safetySettingAudit.remove(safetySettingAudit.size()-1);throw failure;
        }
        Map<String,Object>payload=Map.of("automaticSafetyScanningEnabled",enabled,"imageSafetyScanningEnabled",enabled,"contentSafetyScanningEnabled",true,"audit",event);
        emit("settings",payload);return payload;
    }
    public synchronized Map<String,Object> setAutoQueue(boolean enabled){
        autoQueue=enabled;
        persistRequired();
        Map<String,Object>payload=Map.of("autoQueue",autoQueue,"changedAt",Instant.now().toString());
        emit("settings",payload);
        return payload;
    }

    public synchronized Map<String,Object> snapshot(){return snapshot(true);}

    // Lightweight snapshots do not deep-copy, sort, or serialize any story.
    public synchronized Map<String,Object> snapshot(boolean includeStories){
        List<Map<String,Object>>ss=includeStories
                ?stories.values().stream().map(this::publicStory)
                    .sorted(Comparator.comparingDouble((Map<String,Object>x)->number(x.get("score"))).reversed()).toList()
                :List.of();
        List<Map<String,Object>>ff=feeds.values().stream().map(CommandCenterStore::publicCopy).sorted(Comparator.comparing(x->String.valueOf(x.get("name")))).toList();
        List<Map<String,Object>>ww=workers.values().stream().map(x->{Map<String,Object>c=publicCopy(x);c.put("online",isOnline(x));return c;}).toList();
        List<Map<String,Object>>vv=videos.values().stream().map(CommandCenterStore::publicCopy).toList();
        Map<String,Object>counts=new LinkedHashMap<>();
        counts.put("stories",stories.size());
        counts.put("verified",stories.values().stream().filter(x->Boolean.TRUE.equals(x.get("verified"))).count());
        counts.put("worthy",stories.values().stream().filter(CommandCenterStore::isActionableWorthy).count());
        counts.put("queued",countStatus("QUEUED"));counts.put("producing",countStatus("PRODUCING"));counts.put("complete",countStatus("COMPLETE")+countStatus("COMPLETE_HISTORY"));counts.put("hold",countStatus("HOLD"));counts.put("skipped",countStatus("SKIPPED"));counts.put("failed",countStatus("FAILED"));
        counts.put("toPost",videos.values().stream().filter(v->controllerApproved(v)&&!Boolean.TRUE.equals(v.get("uploaded"))&&!Boolean.TRUE.equals(v.get("scrapped"))).count());
        counts.put("safetyApproved",videos.values().stream().filter(CommandCenterStore::controllerApproved).count());
        counts.put("safetyUnverified",videos.values().stream().filter(v->!controllerApproved(v)).count());
        counts.put("safetyFailures",stories.values().stream().filter(v->String.valueOf(v.getOrDefault("error","")).contains("CONTENT_SAFETY")).count());
        counts.put("uploaded",videos.values().stream().filter(v->Boolean.TRUE.equals(v.get("uploaded"))&&!Boolean.TRUE.equals(v.get("scrapped"))).count());
        counts.put("scrapped",videos.values().stream().filter(v->Boolean.TRUE.equals(v.get("scrapped"))).count());
        counts.put("videoVersions",videos.size());
        counts.put("feedsOk",feeds.values().stream().filter(x->"OK".equals(x.get("status"))).count());counts.put("feedsFailed",feeds.values().stream().filter(x->"FAILED".equals(x.get("status"))).count());counts.put("workersOnline",ww.stream().filter(x->Boolean.TRUE.equals(x.get("online"))).count());
        counts.put("biasQueued",stories.values().stream().filter(x->"QUEUED".equals(x.get("biasAnalysisStatus"))).count());
        counts.put("biasAnalyzing",stories.values().stream().filter(x->"ANALYZING".equals(x.get("biasAnalysisStatus"))).count());
        counts.put("biasComplete",stories.values().stream().filter(x->"COMPLETE".equals(x.get("biasAnalysisStatus"))).count());
        counts.put("memeWorthy",stories.values().stream().filter(this::memeWorthy).count());
        // Cheap current-window funnel; available even from includeStories=false.
        Instant memeRecentCutoff=Instant.now().minus(Duration.ofHours(memeRecentLookbackHours));
        List<Map<String,Object>>recentMemes=stories.values().stream()
                .filter(x->x.get("candidate") instanceof Map<?,?>)
                .filter(x->withinBoardAge(x,memeRecentCutoff)).toList();
        counts.put("memeRecentFound",recentMemes.size());
        counts.put("memeRecentAnalyzed",recentMemes.stream().filter(x->"COMPLETE".equals(x.get("memeAnalysisStatus"))
                &&Objects.equals(x.get("memeAnalyzedInputHash"),x.get("memeAnalysisInputHash"))).count());
        counts.put("memeRecentQueued",recentMemes.stream().filter(x->Set.of("QUEUED","ANALYZING")
                .contains(String.valueOf(x.get("memeAnalysisStatus")))).count());
        counts.put("memeRecentUnscored",recentMemes.stream().filter(x->Set.of("NOT_SCORED","STALE")
                .contains(String.valueOf(x.get("memeAnalysisStatus")))).count());
        counts.put("memeRecentFailed",recentMemes.stream()
                .filter(x->"FAILED".equals(x.get("memeAnalysisStatus"))).count());
        counts.put("memeRecentWorthy",recentMemes.stream().filter(this::memeWorthy).count());
        for(String status:List.of("QUEUED","ANALYZING","COMPLETE","FAILED"))
            counts.put("meme"+status.charAt(0)+status.substring(1).toLowerCase(Locale.ROOT),
                    stories.values().stream().filter(x->status.equals(x.get("memeAnalysisStatus"))).count());
        Map<String,Object>out=new LinkedHashMap<>();out.put("memeThreshold",memeThreshold);out.put("memeRecentLookbackHours",memeRecentLookbackHours);out.put("memeWorthinessEnabled",memeEnabled);out.put("serverTime",Instant.now().toString());out.put("scanning",scanning);out.put("autoQueue",autoQueue);out.put("contentSafetyScanningEnabled",true);out.put("imageSafetyScanningEnabled",automaticSafetyScanningEnabled);out.put("automaticSafetyScanningEnabled",automaticSafetyScanningEnabled);out.put("autoThreshold",autoThreshold);out.put("softWorthThreshold",softWorthThreshold);out.put("singleSourceAutoQueueThreshold",singleSourceAutoQueueThreshold);out.put("maxQueued",maxQueued);out.put("failureMaxRetries",failureMaxRetries);out.put("leaseRecoveryMaxRetries",leaseRecoveryMaxRetries);out.put("jobLeaseSeconds",leaseSeconds);out.put("counts",counts);out.put("lastScan",new LinkedHashMap<>(lastScan));out.put("feeds",ff);out.put("stories",ss);out.put("workers",ww);out.put("videos",vv);return out;
    }


    private static final Set<String> BOARD_STATUSES=Set.of(
            "ALL","DISCOVERED","WORTHY","MEME_WORTHY","MEME_DISCOVERY","VERIFIED","QUEUED","PRODUCING",
            "HOLD","FAILED","COMPLETE","TO_POST","UNSCANNED","UPLOADED","SCRAPPED","SKIPPED");
    private static final Set<String> MEME_DISCOVERY_FILTERS=Set.of(
            "ALL_ANALYZED","EXCELLENT","WORTHY","POSSIBLE","LOW","INSUFFICIENT_EVIDENCE","PENDING","FAILED");

    // Search, filtering and pagination operate on raw in-memory records; only the page
    // is deep-copied into public story objects. Stable ID tie-breaking avoids page drift.
    public synchronized Map<String,Object> boardStories(int requestedPage,int pageSize,String status,String search,int ageHours){
        return boardStories(requestedPage,pageSize,status,search,ageHours,"ALL_ANALYZED");
    }
    public synchronized Map<String,Object> boardStories(int requestedPage,int pageSize,String status,String search,int ageHours,String memeFilter){
        if(requestedPage<1||!Set.of(10,25,50,100).contains(pageSize)
                ||!BOARD_STATUSES.contains(status)||!Set.of(0,1,2,3,4,6,8,12,24,48,72).contains(ageHours)
                ||!MEME_DISCOVERY_FILTERS.contains(memeFilter))
            throw new IllegalArgumentException("Invalid board pagination or filter parameter");
        boolean discovery="MEME_DISCOVERY".equals(status);
        boolean memeView=discovery||"MEME_WORTHY".equals(status);
        String query=search==null?"":search.trim().toLowerCase(Locale.ROOT);
        Instant cutoff=ageHours>0?Instant.now().minus(Duration.ofHours(ageHours)):null;
        List<Map<String,Object>>matches=new ArrayList<>();
        Map<String,Object>facets=new LinkedHashMap<>();
        for(String key:BOARD_STATUSES)facets.put(key,0L);
        Iterable<Map<String,Object>>source=memeView?stories.values():boardEntries();
        for(Map<String,Object>story:source){
            String rawStatus=String.valueOf(story.getOrDefault("status",""));
            boolean recent=withinBoardAge(story,cutoff);
            // Rail counts ignore search and mirror the existing browser's age
            // behavior. Queue/producing/hold counts are intentionally age-exempt.
            for(String key:BOARD_STATUSES){
                if(!Set.of("MEME_WORTHY","MEME_DISCOVERY").contains(key)
                        &&(recent||isOperationalBoardStatus(key))&&matchesBoardStatus(story,rawStatus,key))
                    facets.put(key,((Long)facets.get(key))+1);
            }
            if(discovery?!matchesMemeDiscovery(story,memeFilter):!matchesBoardStatus(story,rawStatus,status))continue;
            if(!isOperationalBoardStatus(status)&&!recent)continue;
            if(!query.isEmpty()&&!boardSearchText(story).contains(query))continue;
            matches.add(memeView?new LinkedHashMap<>(story):story);
        }
        {
            long count=stories.values().stream().filter(this::memeWorthy)
                    .filter(x->withinBoardAge(x,cutoff)).count();
            facets.put("MEME_WORTHY",count);
            facets.put("MEME_DISCOVERY",stories.values().stream()
                    .filter(x->matchesMemeDiscovery(x,"ALL_ANALYZED"))
                    .filter(x->withinBoardAge(x,cutoff)).count());
        }
        if(memeView){
            for(Map<String,Object>m:matches){
                m.put("memeCandidate",true);
                m.put("boardEntryId",String.valueOf(m.get("id"))+"::MEME_CANDIDATE");
            }
        }
        matches.sort(Comparator
                .comparingDouble((Map<String,Object>x)->memeView
                        ?(x.get("memeScore") instanceof Number n?n.doubleValue():-1.0)
                        :number(x.get("score"))).reversed()
                .thenComparing(x->String.valueOf(x.getOrDefault("id","")))
                .thenComparingInt(x->"FRAMING_EXPOSURE".equals(x.get("entryMode"))?1:
                        "MEME_RAGEBAIT".equals(x.get("entryMode"))?2:0));
        int total=matches.size();
        int totalPages=Math.max(1,(int)((total+(long)pageSize-1)/pageSize));
        int page=Math.min(requestedPage,totalPages);
        int start=(int)(((long)page-1)*pageSize);
        int end=Math.min(total,start+pageSize);
        List<Map<String,Object>>publicPage=new ArrayList<>(end-start);
        for(int i=start;i<end;i++)publicPage.add(publicStory(matches.get(i)));
        Map<String,Object>out=new LinkedHashMap<>();
        out.put("stories",publicPage);out.put("page",page);out.put("pageSize",pageSize);
        out.put("total",total);out.put("totalPages",totalPages);out.put("facets",facets);
        return out;
    }

    /**
     * Operationally there is ONE RSS story/queue lease, but each produced format
     * is an independently actionable board item. Project the two rows here
     * rather than duplicating the job, which would break claim/retry semantics.
     *
     * Only the most recent completed version of each format is shown on the
     * Story Operations Board. Older versions remain in the posting ledger.
     * The archive is indexed once to avoid O(stories * videoVersions) scans.
     */
    private List<Map<String,Object>>boardEntries(){
        Map<String,Map<ProductionMode,Map<String,Object>>>latest=new HashMap<>();
        for(Map<String,Object>video:videos.values()){
            String id=String.valueOf(video.getOrDefault("storyId",video.getOrDefault("jobId","")));
            if(!stories.containsKey(id))continue;
            ProductionMode mode=ProductionMode.fromPersisted(video.get("productionMode"));
            Map<ProductionMode,Map<String,Object>>modes=latest.computeIfAbsent(id,k->new EnumMap<>(ProductionMode.class));
            Map<String,Object>old=modes.get(mode);
            if(old==null||integer(video.get("version"))>integer(old.get("version")))
                modes.put(mode,video);
        }
        List<Map<String,Object>>rows=new ArrayList<>(stories.size()*3);
        for(Map<String,Object>story:stories.values()){
            String id=String.valueOf(story.get("id"));
            Map<ProductionMode,Map<String,Object>>modes=latest.getOrDefault(id,Map.of());
            // Historical paired versions are shown from the archive. In manual-only
            // mode, legacy pairing flags must not invent a new waiting review.
            boolean paired=pairFramingAfterStandard&&(story.containsKey("pairedVideoState")
                    ||story.containsKey("pairedStandardVersionId")
                    ||story.containsKey("pairedFramingVersionId"));
            ProductionMode active=ProductionMode.fromPersisted(story.get("productionMode"));
            // Untouched RSS discovery entries are still one normal story card.
            boolean standard=paired||modes.containsKey(ProductionMode.STANDARD)
                    ||active==ProductionMode.STANDARD||active==ProductionMode.MEME_RAGEBAIT
                    ||Boolean.TRUE.equals(story.get("pendingMemeRequest"));
            boolean review=paired||modes.containsKey(ProductionMode.FRAMING_EXPOSURE)
                    ||active==ProductionMode.FRAMING_EXPOSURE;
            if(standard)rows.add(boardEntry(story,ProductionMode.STANDARD,
                    modes.get(ProductionMode.STANDARD),active==ProductionMode.STANDARD));
            if(review){
                // A new remake cycle must show its NEXT review as waiting,
                // not disguise an older archived review as the new companion.
                Map<String,Object>reviewVideo=modes.get(ProductionMode.FRAMING_EXPOSURE);
                if(paired&&active==ProductionMode.STANDARD
                        &&Set.of("STANDARD_QUEUED","STANDARD_PRODUCING","STANDARD_FAILED")
                            .contains(String.valueOf(story.get("pairedVideoState"))))
                    reviewVideo=null;
                rows.add(boardEntry(story,ProductionMode.FRAMING_EXPOSURE,
                        reviewVideo,active==ProductionMode.FRAMING_EXPOSURE));
            }
            if(modes.containsKey(ProductionMode.MEME_RAGEBAIT)
                    ||active==ProductionMode.MEME_RAGEBAIT
                    ||Boolean.TRUE.equals(story.get("pendingMemeRequest")))
                rows.add(boardEntry(story,ProductionMode.MEME_RAGEBAIT,
                        modes.get(ProductionMode.MEME_RAGEBAIT),active==ProductionMode.MEME_RAGEBAIT));
        }
        return rows;
    }

    private Map<String,Object>boardEntry(Map<String,Object>story,ProductionMode mode,
            Map<String,Object>completed,boolean active){
        Map<String,Object>row=new LinkedHashMap<>(story);
        String sourceId=String.valueOf(story.get("id"));
        String originalTitle=String.valueOf(story.getOrDefault("topic",""));
        String name=mode==ProductionMode.FRAMING_EXPOSURE
                ?"Narrative Review: "+originalTitle:mode==ProductionMode.MEME_RAGEBAIT
                    ?"Meme Roast: "+originalTitle:originalTitle;
        row.put("boardEntryId",sourceId+"::"+mode.name());
        row.put("sourceStoryId",sourceId);
        row.put("entryMode",mode.name());
        row.put("productionMode",mode.name());
        row.put("displayTitle",name);
        boolean live=active&&!Set.of("COMPLETE","COMPLETE_HISTORY").contains(
                String.valueOf(story.getOrDefault("status","")));
        row.put("entryActive",live);
        row.put("entryHasVideo",completed!=null&&!live);
        row.put("publicationApproved",false);
        row.put("unscannedArchive",false);
        row.put("entryMayRemake","COMPLETE".equals(String.valueOf(story.get("status")))
                &&completed!=null);
        if(mode==ProductionMode.MEME_RAGEBAIT&&Boolean.TRUE.equals(story.get("pendingMemeRequest"))&&!active){
            row.put("status","WAITING");row.put("stage","WAITING_FOR_STORY_SLOT");
            row.put("detail","Meme roast saved; waiting for the current video and any paired review");
            row.put("entryHasVideo",false);row.put("entryMayRemake",false);
            row.remove("currentVideoVersionId");row.remove("videoFilename");
        }else if(completed!=null&&!live){
            row.put("status","COMPLETE");
            row.put("stage","COMPLETE");
            row.put("progress",100);
            row.put("videoVersion",completed.get("version"));
            row.put("currentVideoVersionId",completed.get("versionId"));
            row.put("videoFilename",completed.getOrDefault("filename",""));
            row.put("serverVideo",completed.getOrDefault("path",""));
            row.put("completedAt",completed.getOrDefault("completedAt",""));
            row.put("safetyStatus",completed.getOrDefault("safetyStatus","NOT_SCANNED"));
            row.put("publicationApproved",controllerApproved(completed));
            row.put("unscannedArchive",isUnscannedArchive(completed));
            // The archived version is authoritative for this format; keep legacy
            // draft records in persisted history, not on the current board card.
            row.remove("localDraft");
            for(String key:List.of("ttsEngine","ttsVoice","visualMode","comfyCheckpoint","comfyImages"))
                if(completed.containsKey(key))row.put(key,completed.get(key));else row.remove(key);
            copyPublicationState(completed,row);
            row.remove("lastFailure");row.remove("failureType");row.remove("error");
            row.put("detail",mode==ProductionMode.STANDARD
                    ?"Original report archived as "+completed.get("versionId")
                    :mode==ProductionMode.FRAMING_EXPOSURE
                        ?"Narrative review archived as "+completed.get("versionId")
                        :"Meme roast archived as "+completed.get("versionId"));
        }else if(!active){
            // Second card is visible as soon as the first report is chosen,
            // even though the dependent review is not yet claimable.
            row.put("status","WAITING");
            row.put("stage","WAITING_FOR_NORMAL_VIDEO");
            row.put("progress",0);
            row.put("detail","Waiting for original news video to complete");
            if(mode==ProductionMode.STANDARD){
                row.put("status","DISCOVERED");row.put("stage","DISCOVERED");
                row.put("detail","Original news video has not been queued");
            }
            row.put("entryMayRemake",false);
            row.remove("currentVideoVersionId");
            row.remove("videoVersion");
            row.remove("videoFilename");
            row.remove("lastFailure");row.remove("error");
            row.put("uploaded",false);row.put("scrapped",false);
            String pair=String.valueOf(story.getOrDefault("pairedVideoState",""));
            if(mode==ProductionMode.FRAMING_EXPOSURE&&"FRAMING_SKIPPED".equals(pair)){
                row.put("status","SKIPPED");
                row.put("stage","SKIPPED");
                row.put("detail",story.getOrDefault("detail","Narrative review could not be queued"));
            }else if(mode==ProductionMode.FRAMING_EXPOSURE&&"STANDARD_FAILED".equals(pair)){
                row.put("status","HOLD");
                row.put("stage","WAITING_FOR_NORMAL_RETRY");
                row.put("detail","Original video failed; review cannot start until it succeeds");
            }
        }else{
            row.remove("currentVideoVersionId");
            row.remove("videoVersion");
            row.remove("videoFilename");
            row.put("uploaded",false);row.put("scrapped",false);
        }
        return row;
    }

    private static boolean isOperationalBoardStatus(String status){
        return "QUEUED".equals(status)||"PRODUCING".equals(status)||"HOLD".equals(status);
    }
    private boolean matchesBoardStatus(Map<String,Object>m,String rawStatus,String filter){
        return switch(filter){
            case "ALL"->true;
            case "COMPLETE"->rawStatus.startsWith("COMPLETE");
            case "TO_POST"->isToPost(m);
            case "UNSCANNED"->isUnscannedReview(m);
            case "QUEUED"->"QUEUED".equals(rawStatus)||"WAITING".equals(rawStatus);
            case "UPLOADED"->Boolean.TRUE.equals(m.get("uploaded"))&&!Boolean.TRUE.equals(m.get("scrapped"));
            case "SCRAPPED"->Boolean.TRUE.equals(m.get("scrapped"));
            case "WORTHY"->isActionableWorthy(m);
            case "MEME_WORTHY"->memeWorthy(m);
            default->rawStatus.equals(filter);
        };
    }
    /** Browse completed Ollama judgments without hiding scores below the publishing threshold. */
    private boolean matchesMemeDiscovery(Map<String,Object>m,String filter){
        if(!(m.get("candidate") instanceof Map<?,?>))return false;
        String status=String.valueOf(m.getOrDefault("memeAnalysisStatus","NOT_SCORED"));
        if("PENDING".equals(filter))return Set.of("QUEUED","ANALYZING").contains(status);
        if("FAILED".equals(filter))return "FAILED".equals(status);
        if(!"COMPLETE".equals(status)
                ||!Objects.equals(m.get("memeAnalyzedInputHash"),m.get("memeAnalysisInputHash")))return false;
        if("ALL_ANALYZED".equals(filter))return true;
        boolean insufficient="INSUFFICIENT_EVIDENCE".equals(m.get("memeClassification"))
                ||"INSUFFICIENT_EVIDENCE".equals(m.get("memeAnalysis") instanceof Map<?,?> a
                        ?a.get("evidenceStatus"):null);
        if("INSUFFICIENT_EVIDENCE".equals(filter))return insufficient;
        if(insufficient||!(m.get("memeScore") instanceof Number n))return false;
        double score=n.doubleValue();
        return switch(filter){
            case "EXCELLENT"->score>=Math.max(memeThreshold,memeExcellentThreshold());
            case "WORTHY"->score>=memeThreshold;
            case "POSSIBLE"->score>=55&&score<memeThreshold;
            case "LOW"->score<55;
            default->false;
        };
    }
    private int memeExcellentThreshold(){
        // Classifications from Ollama are stored at scoring time; use the current
        // configured threshold for browsing without mutating the stored decision.
        return memeExcellent;
    }
    private boolean memeWorthy(Map<String,Object>m){return memeWorthyStatic(m,memeThreshold);}
    private static boolean memeWorthyStatic(Map<String,Object>m){
        return memeWorthyStatic(m,72);
    }
    private static boolean memeWorthyStatic(Map<String,Object>m,int threshold){
        if(!(m.get("candidate") instanceof Map<?,?>))return false;
        String decision=String.valueOf(m.getOrDefault("memeManualDecision","AUTO"));
        if("NOT_WORTH".equals(decision))return false;
        if("WORTH".equals(decision))return true;
        return "COMPLETE".equals(m.get("memeAnalysisStatus"))
                &&m.get("memeScore") instanceof Number n&&n.doubleValue()>=threshold
                &&Objects.equals(m.get("memeAnalyzedInputHash"),m.get("memeAnalysisInputHash"));
    }
    private static boolean withinBoardAge(Map<String,Object>m,Instant cutoff){
        if(cutoff==null)return true;
        try{
            String published=String.valueOf(m.getOrDefault("latestPublishedAt",""));
            // Future publications were previously clamped to age zero in the UI.
            return !Instant.parse(published).isBefore(cutoff);
        }catch(Exception e){return false;}
    }
    private static String boardSearchText(Map<String,Object>m){
        StringBuilder sb=new StringBuilder();
        for(String key:List.of("topic","displayTitle","entryMode","category","uploadedPlatform","uploadNote","scrapReason",
                "lastFailure","failureType","assignedWorker","lastAssignedWorker")){
            Object value=m.get(key);
            if(value!=null)sb.append(value).append(' ');
        }
        Object publishers=m.get("publishers");
        if(publishers instanceof Collection<?> collection)
            for(Object publisher:collection)sb.append(publisher).append(' ');
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private Map<String,Object>feed(SourceConfig s){
        String key=s.url();Map<String,Object>m=feeds.computeIfAbsent(key,k->new LinkedHashMap<>());m.put("name",s.name());m.put("url",s.url());m.put("category",s.category());return m;
    }
    private Map<String,Object>requireStory(String id){Map<String,Object>m=stories.get(id);if(m==null)throw new IllegalArgumentException("Unknown story: "+id);return m;}
    private long countStatus(String status){return stories.values().stream().filter(x->status.equals(x.get("status"))).count();}
    private int queueDepth(){return (int)stories.values().stream().filter(x->{String s=String.valueOf(x.get("status"));return s.equals("QUEUED")||s.equals("PRODUCING");}).count();}
    private static boolean terminalOrManual(String s){return Set.of("HOLD","SKIPPED","QUEUED","PRODUCING","COMPLETE","COMPLETE_HISTORY","FAILED").contains(s);}
    private static int stageProgress(String s){return switch(s){case "VERIFY"->20;case "SCRIPT"->34;case "TTS"->52;case "VISUALS"->68;case "RENDER"->84;case "AUDIT"->96;case "APPROVED"->99;case "REJECTED"->0;default->25;};}
    private static double number(Object x){return x instanceof Number n?n.doubleValue():0;}
    private static int integer(Object x){return x instanceof Number n?n.intValue():0;}
    private boolean claimEligible(Map<String,Object>m,String workerId){
        if(!"default-news".equals(narration.theme())){
            Map<String,Object> node=workers.get(workerId);
            if(node==null||!(node.get("capabilities") instanceof List<?> caps)||!caps.contains("narration_theme_v1")){
                m.put("stage","WAITING_FOR_COMPATIBLE_WORKER");m.put("detail","Update worker for narration theme");return false;
            }
        }
        if(narration.effectsEnabled()){
            Map<String,Object> node=workers.get(workerId);
            if(node==null||!(node.get("capabilities") instanceof List<?> caps)||!caps.contains("voice_effects_v1")){
                m.put("stage","WAITING_FOR_COMPATIBLE_WORKER");m.put("detail","Update worker for voice effects");return false;
            }
        }
        if("qwen-clone".equals(narration.engine())&&!workerHasVoice(workers.get(workerId),narration.voice())){
            m.put("stage","WAITING_FOR_COMPATIBLE_WORKER");m.put("detail","Waiting for a worker with voice profile "+narration.voice());return false;
        }
        if(!"auto".equals(narration.engine())){
            Map<String,Object> voiceWorker=workers.get(workerId);
            if(voiceWorker==null||!(voiceWorker.get("capabilities") instanceof List<?> voiceCapabilities)||!voiceCapabilities.contains("narration_selection_v1")){
                m.put("stage","WAITING_FOR_COMPATIBLE_WORKER");m.put("detail","Update worker for narration selection");return false;
            }
        }
        if(!automaticSafetyScanningEnabled){
            Map<String,Object> worker=workers.get(workerId);
            if(worker==null||!(worker.get("capabilities") instanceof List<?> capabilities)||!capabilities.contains("automatic_safety_setting_v2")){
                m.put("stage","WAITING_FOR_COMPATIBLE_WORKER");m.put("detail","Update worker for master scanner toggle");return false;
            }
        }
        ProductionMode mode=ProductionMode.fromPersisted(m.get("productionMode"));
        if(mode==ProductionMode.STANDARD)return true;
        Map<String,Object>worker=workers.get(workerId);
        String capability=mode==ProductionMode.MEME_RAGEBAIT?"meme_ragebait_v1":"framing_exposure_v1";
        if(worker==null||!(worker.get("capabilities") instanceof List<?> capabilities)
                ||!capabilities.contains(capability)){
            m.put("stage","WAITING_FOR_COMPATIBLE_WORKER");
            m.put("detail","WAITING FOR COMPATIBLE WORKER: "+capability);
            return false;
        }
        if(mode==ProductionMode.MEME_RAGEBAIT)return true;
        if(!"COMPLETE".equals(String.valueOf(m.get("biasAnalysisStatus")))
                ||!String.valueOf(m.getOrDefault("biasAnalysisInputHash","")).equals(String.valueOf(m.getOrDefault("framingInputHash","")))){
            m.put("stage","WAITING_FOR_FRAMING_ANALYSIS");return false;
        }
        if(!(m.get("framingAnalysis") instanceof Map<?,?>))return false;
        Map<String,Object>analysis=Json.object(m.get("framingAnalysis"));
        // Absence of political slant is a valid finding, not a reason to refuse analysis.
        // The experimental script must report that conclusion rather than invent a bias.
        return true;
    }
    private static boolean retryReady(Map<String,Object>m){
        Object raw=m.get("retryNotBefore");
        if(raw==null)return true;
        try{return !Instant.parse(String.valueOf(raw)).isAfter(Instant.now());}
        catch(Exception ignored){return true;}
    }
    private static void resetFailureRetryState(Map<String,Object>m){
        m.remove("failureCount");m.remove("retryNotBefore");m.remove("lastFailure");m.remove("lastFailedAt");m.remove("lastFailedStage");m.remove("failureType");m.remove("failureRecoverable");m.remove("recommendedAction");m.remove("leaseRecoveries");m.remove("productionEpoch");
    }
    /** Resolve only the latest completed archive record for its own story and format.
     * Review is independent of publication approval; the HTTP handler verifies bytes.
     */
    public synchronized Map<String,Object> currentReviewRecord(String versionId){
        Map<String,Object>v=videos.get(versionId);
        if(v==null||!stories.containsKey(String.valueOf(v.get("storyId"))))return null;
        ProductionMode mode=ProductionMode.fromPersisted(v.get("productionMode"));
        for(Map<String,Object>other:videos.values()){
            if(Objects.equals(v.get("storyId"),other.get("storyId"))
                    &&mode==ProductionMode.fromPersisted(other.get("productionMode"))
                    &&integer(other.get("version"))>integer(v.get("version")))return null;
        }
        return deepCopyMap(v);
    }
    private static boolean controllerApproved(Map<String,Object>v){
        return "APPROVED_FOR_EXPORT".equals(v.get("safetyStatus"))
                &&v.get("safetyManifest") instanceof Map<?,?> manifest
                &&"CONTROLLER_INDEPENDENT_RESCAN".equals(
                        Json.object(manifest).get("approvalOrigin"));
    }
    private boolean isUnscannedReview(Map<String,Object>m){
        if(!"COMPLETE".equals(m.get("status"))||!Boolean.TRUE.equals(m.get("entryHasVideo"))
                ||Boolean.TRUE.equals(m.get("uploaded"))||Boolean.TRUE.equals(m.get("scrapped")))return false;
        Map<String,Object>v=videos.get(String.valueOf(m.getOrDefault("currentVideoVersionId","")));
        return isUnscannedArchive(v);
    }
    private static boolean isUnscannedArchive(Map<String,Object>v){
        return v!=null&&"NOT_SCANNED".equals(v.get("safetyStatus"))
                &&v.get("safetyManifest") instanceof Map<?,?> manifest
                &&"CONTROLLER_UNSCANNED_ARCHIVE".equals(manifest.get("approvalOrigin"))
                &&Boolean.FALSE.equals(manifest.get("publicationAllowed"))
                &&manifest.get("controllerEncodedAudit") instanceof Map<?,?> encoded
                &&"approved".equals(encoded.get("status"));
    }
    private boolean isToPost(Map<String,Object>m){
        Map<String,Object>v=currentVideo(m);
        return "COMPLETE".equals(String.valueOf(m.get("status")))
                &&v!=null&&controllerApproved(v)
                &&Boolean.TRUE.equals(m.getOrDefault("entryHasVideo",true))
                &&!Boolean.TRUE.equals(m.get("uploaded"))
                &&!Boolean.TRUE.equals(m.get("scrapped"));
    }
    private Map<String,Object>currentVideo(Map<String,Object>story){
        String current=String.valueOf(story.getOrDefault("currentVideoVersionId",""));
        if(!current.isBlank()&&videos.containsKey(current))return videos.get(current);
        String storyId=String.valueOf(story.getOrDefault("id",""));
        return videos.values().stream()
                .filter(v->storyId.equals(String.valueOf(v.get("storyId"))))
                .max(Comparator.comparingInt(v->integer(v.get("version"))))
                .orElse(null);
    }
    private Map<String,Object>resolveVideo(String storyId,String versionId){
        if(versionId!=null&&!versionId.isBlank()){
            Map<String,Object>v=videos.get(versionId);
            return v!=null&&storyId.equals(String.valueOf(v.get("storyId")))?v:null;
        }
        return currentVideo(requireStory(storyId));
    }
    private static boolean isCurrentVideo(Map<String,Object>story,Map<String,Object>video){
        return String.valueOf(video.getOrDefault("versionId","")).equals(String.valueOf(story.getOrDefault("currentVideoVersionId","")));
    }
    private int nextVideoVersion(String storyId){
        return videos.values().stream()
                .filter(v->storyId.equals(String.valueOf(v.get("storyId"))))
                .mapToInt(v->integer(v.get("version"))).max().orElse(0)+1;
    }
    private static String videoVersionId(String storyId,int version){return storyId+"#v"+version;}
    private static void copyPublicationState(Map<String,Object>from,Map<String,Object>to){
        to.put("uploaded",Boolean.TRUE.equals(from.get("uploaded")));
        to.put("scrapped",Boolean.TRUE.equals(from.get("scrapped")));
        for(String key:List.of("uploadedAt","uploadedPlatform","uploadNote","uploadUpdatedAt","uploadHistory","scrappedAt","scrapReason","scrapUpdatedAt","scrapHistory"))
            copyOrRemove(from,to,key);
    }
    private static void clearCurrentPublicationState(Map<String,Object>m){
        m.put("uploaded",false);m.put("scrapped",false);
        for(String key:List.of("uploadedAt","uploadedPlatform","uploadNote","uploadUpdatedAt","uploadHistory","scrappedAt","scrapReason","scrapUpdatedAt","scrapHistory"))m.remove(key);
    }
    private static void clearCurrentMediaResult(Map<String,Object>m){
        for(String key:List.of("serverVideo","videoFilename","videoBytes","completedAt","result","ttsEngine","ttsVoice","visualMode","comfyCheckpoint","comfyImages","proceduralImages","comfyStatus","kokoroFailure"))m.remove(key);
    }
    private static void appendStateHistory(Map<String,Object>target,String key,Instant now,Map<String,Object>values){
        List<Object>history=new ArrayList<>();
        Object existing=target.get(key);
        if(existing instanceof List<?>list)history.addAll(list);
        Map<String,Object>event=new LinkedHashMap<>();event.put("at",now.toString());
        for(var e:values.entrySet())if(e.getValue()!=null&&!String.valueOf(e.getValue()).isBlank())event.put(e.getKey(),e.getValue());
        if(values.containsKey("uploaded"))event.put("uploaded",values.get("uploaded"));
        if(values.containsKey("scrapped"))event.put("scrapped",values.get("scrapped"));
        history.add(event);while(history.size()>50)history.remove(0);target.put(key,history);
    }

    private static void appendProductionAttempt(Map<String,Object>target,Instant now,Map<String,Object>values){
        Map<String,Object>withMode=new LinkedHashMap<>(values);
        withMode.put("productionMode",ProductionMode.fromPersisted(target.get("productionMode")).name());
        appendStateHistory(target,"productionAttempts",now,withMode);
        Object raw=target.get("productionAttempts");
        if(raw instanceof List<?> list&&list.size()>20)target.put("productionAttempts",new ArrayList<>(list.subList(list.size()-20,list.size())));
    }
    private static String framingFingerprint(StoryCluster cluster){
        return Hashing.sha256(cluster.articles.stream().map(a->
                a.id()+"|"+a.title()+"|"+a.description()+"|"+a.bodyText())
                .sorted().reduce("",(a,b)->a+"|"+b));
    }

    /** Preserve previously fetched article bodies across routine RSS rescans,
     * but invalidate them when the publisher, headline, URL, or description changes. */
    private static NewsPipeline.Candidate retainEnrichedEvidence(NewsPipeline.Candidate current,Object saved){
        if(!(saved instanceof Map<?,?>))return current;
        NewsPipeline.Candidate previous;
        try{previous=NewsPipeline.Candidate.fromMap(Json.object(saved));}
        catch(RuntimeException e){return current;}
        Map<String,Article>byId=new HashMap<>();
        for(Article a:previous.cluster().articles)byId.put(a.id(),a);
        List<Article>retained=new ArrayList<>();
        boolean changed=false;
        for(Article a:current.cluster().articles){
            Article old=byId.get(a.id());
            if(old!=null&&a.bodyText().isBlank()&&!old.bodyText().isBlank()
                    &&a.publisher().equals(old.publisher())&&a.title().equals(old.title())
                    &&a.description().equals(old.description())&&a.url().equals(old.url())
                    &&a.canonicalUrl().equals(old.canonicalUrl())){
                retained.add(new Article(a.id(),a.publisher(),a.title(),a.url(),a.canonicalUrl(),
                        a.publishedAt(),a.discoveredAt(),a.author(),a.category(),a.description(),
                        old.bodyText(),a.language(),a.sourceTrustTier(),a.authoritativePrimary(),a.publicationDate()));
                changed=true;
            }else retained.add(a);
        }
        if(!changed)return current;
        StoryCluster cluster=current.cluster();
        return new NewsPipeline.Candidate(new StoryCluster(cluster.id,cluster.topic,retained,
                cluster.entities,cluster.fingerprint),current.factPackage(),current.score());
    }

    private static boolean nonTransientFailure(String message){
        String lower=message==null?"":message.toLowerCase(Locale.ROOT);
        return lower.contains("meme_script_validation_failed")
                ||lower.contains("meme_hook_failure")
                ||lower.contains("meme_evidence_missing")
                ||lower.contains("meme_evidence_failure")
                ||lower.contains("meme_editorial_review_required")
                ||lower.contains("framing_script_validation_failed")
                ||lower.contains("framing_script_format_failed")
                ||lower.contains("framing_ollama_output_limit")
                ||lower.contains("insufficient_framing_evidence")
                ||lower.contains("stale_framing_evidence")
                ||lower.contains("locked political framing opening changed")
                ||lower.contains("content_safety");
    }
    private static String failureTypeForStage(String stage,String message){
        String lower=message==null?"":message.toLowerCase(Locale.ROOT);
        if(lower.contains("content_safety"))return "CONTENT_SAFETY_BLOCKED";
        if(lower.contains("meme_script_validation_failed"))return "MEME_SCRIPT_VALIDATION_FAILURE";
        if(lower.contains("meme_hook_failure"))return "MEME_HOOK_FAILURE";
        if(lower.contains("meme_editorial_review_required"))return "MEME_EDITORIAL_REVIEW_REQUIRED";
        if(lower.contains("meme_evidence_missing")||lower.contains("meme_evidence_failure"))
            return "MEME_EVIDENCE_FAILURE";
        if(lower.contains("ollama_failure"))return "OLLAMA_FAILURE";
        if(lower.contains("framing_ollama_failure"))return "OLLAMA_FAILURE";
        if(lower.contains("framing_ollama_output_limit"))return "OLLAMA_OUTPUT_LIMIT";
        if(lower.contains("framing_script_format_failed"))return "OLLAMA_FORMAT_FAILURE";
        if(lower.contains("framing_script_validation_failed")
                ||lower.contains("script validation failed")
                ||lower.contains("repair segment ")
                ||lower.contains("unsupported numerical claim")
                ||lower.contains("expected exactly six analysis segments"))return "SCRIPT_FAILURE";
        if(lower.contains("insufficient_framing_evidence"))return "EVIDENCE_FAILURE";
        if(lower.contains("stale_framing_evidence"))return "STALE_EVIDENCE_FAILURE";
        if(lower.contains("ollama http")||lower.contains("ollama output hit")
                ||lower.contains("ollama returned an empty response"))return "OLLAMA_FAILURE";
        if(lower.contains("upload")||lower.contains("/video"))return "UPLOAD_FAILURE";
        return switch(stage==null?"":stage.toUpperCase(Locale.ROOT)){
            case "VERIFY"->"VERIFICATION_FAILURE";
            case "SCRIPT"->"SCRIPT_FAILURE";
            case "TTS"->"TTS_FAILURE";
            case "VISUALS"->"VISUAL_FAILURE";
            case "RENDER","AUDIT"->"RENDER_FAILURE";
            case "APPROVED"->"POST_PRODUCTION_FAILURE";
            default->"PRODUCTION_FAILURE";
        };
    }
    private static void copyOrRemove(Map<String,Object>from,Map<String,Object>to,String key){
        if(from.containsKey(key))to.put(key,from.get(key));else to.remove(key);
    }
    private static String safeText(String x,int max){
        if(x==null)return "";
        String s=x.replaceAll("\\s+"," ").trim();
        return s.length()<=max?s:s.substring(0,max);
    }
    private void renewLease(Map<String,Object>m){if("PRODUCING".equals(String.valueOf(m.get("status"))))m.put("leaseUntil",Instant.now().plusSeconds(leaseSeconds).toString());}
    private static void clearLease(Map<String,Object>m){m.remove("leaseUntil");}
    private int recoverExpiredLeases(boolean announce){
        int recovered=0;Instant now=Instant.now();
        for(Map<String,Object>m:stories.values()){
            if(!"PRODUCING".equals(String.valueOf(m.get("status"))))continue;
            boolean expired=true;Object raw=m.get("leaseUntil");
            if(raw!=null)try{expired=!Instant.parse(String.valueOf(raw)).isAfter(now);}catch(Exception ignored){}
            if(!expired)continue;
            String previous=String.valueOf(m.getOrDefault("assignedWorker","unknown"));
            String failedStage=String.valueOf(m.getOrDefault("stage","UNKNOWN"));
            int leaseRecoveries=integer(m.get("leaseRecoveries"))+1;
            m.put("lastAssignedWorker",previous);m.put("leaseRecoveries",leaseRecoveries);
            appendProductionAttempt(m,now,Map.of(
                    "event","LEASE_EXPIRED",
                    "attempt",Math.max(1,integer(m.get("claimCount"))),
                    "worker",previous,
                    "stage",failedStage,
                    "failureType","WORKER_LEASE_EXPIRED"
            ));
            m.remove("assignedWorker");m.remove("jobStartedAt");m.remove("leaseUntil");m.remove("claimId");
            if(leaseRecoveries<=leaseRecoveryMaxRetries){
                m.put("status","QUEUED");m.put("stage","QUEUED");m.put("progress",15);m.put("queuedAt",now.toString());
                m.put("failureType","WORKER_LEASE_EXPIRED");
                m.put("detail","Worker lease expired; automatic recovery "+leaseRecoveries+"/"+leaseRecoveryMaxRetries+" requeued");
            }else{
                m.put("status","FAILED");m.put("stage","FAILED");m.put("progress",0);m.put("failureType","WORKER_LEASE_EXHAUSTED");
                m.put("lastFailure","Worker lease expired "+leaseRecoveries+" times; automatic lease recovery stopped.");
                m.put("lastFailedAt",now.toString());m.put("error",m.get("lastFailure"));
                m.put("detail","Worker lease recovery exhausted; manual retry required");
                if(ProductionMode.fromPersisted(m.get("productionMode"))==ProductionMode.FRAMING_EXPOSURE&&
                        String.valueOf(m.getOrDefault("pairedVideoState","")).startsWith("FRAMING_"))
                    m.put("pairedVideoState","FRAMING_FAILED");
                else if(ProductionMode.fromPersisted(m.get("productionMode"))==ProductionMode.STANDARD&&
                        String.valueOf(m.getOrDefault("pairedVideoState","")).startsWith("STANDARD_"))
                    m.put("pairedVideoState","STANDARD_FAILED");
            }
            recovered++;if(announce)emit("story",publicStory(m));
        }
        return recovered;
    }
    private int recoverExpiredBiasLeases(boolean announce){
        int recovered=0;Instant now=Instant.now();
        for(Map<String,Object>m:stories.values()){
            if(!"ANALYZING".equals(String.valueOf(m.get("biasAnalysisStatus"))))continue;
            boolean expired=true;Object raw=m.get("biasAnalysisLeaseUntil");
            if(raw!=null)try{expired=!Instant.parse(String.valueOf(raw)).isAfter(now);}catch(Exception ignored){}
            if(!expired)continue;
            String previous=String.valueOf(m.getOrDefault("biasAssignedWorker","unknown"));
            m.put("biasLastAssignedWorker",previous);m.remove("biasAssignedWorker");m.remove("biasAnalysisLeaseUntil");
            m.put("biasAnalysisStatus","QUEUED");m.put("biasAnalysisQueuedAt",now.toString());
            m.put("biasAnalysisError","Analysis worker lease expired; automatically requeued.");
            m.put("biasLeaseRecoveries",integer(m.get("biasLeaseRecoveries"))+1);
            recovered++;if(announce)emit("story",publicStory(m));
        }
        return recovered;
    }
    private static String valueAfter(String text,String marker){int i=text.indexOf(marker);return i<0?"":text.substring(i+marker.length()).trim();}
    private static String valueAfter(String text,String marker,String until){int i=text.indexOf(marker);if(i<0)return "";String tail=text.substring(i+marker.length());int j=tail.indexOf(until);return (j<0?tail:tail.substring(0,j)).trim();}
    private static String safe(String x){return x==null?"":x.length()>1000?x.substring(0,1000):x;}
    private static boolean claimMatches(Map<String,Object>m,String claimId){
        // Older workers may not send a token. Updated workers always do, so stale
        // callbacks remain distinguishable even when the same worker ID reclaims a job.
        return claimId==null||claimId.isBlank()||claimId.equals(m.get("claimId"));
    }
    private static boolean workerOwnsActiveJob(Map<String,Object>m,String workerId,String claimId){
        return "PRODUCING".equals(m.get("status"))
            &&(workerId==null||workerId.isBlank()||workerId.equals(m.get("assignedWorker")))
            &&claimMatches(m,claimId);
    }
    private static boolean isOnline(Map<String,Object>x){try{return Duration.between(Instant.parse(String.valueOf(x.get("lastSeen"))),Instant.now()).toSeconds()<45;}catch(Exception e){return false;}}
    private Map<String,Object>publicStory(Map<String,Object>m){Map<String,Object>x=new LinkedHashMap<>(m);x.remove("candidate");x=deepCopyMap(x);x.put("actionableWorthy",isActionableWorthy(m));Map<String,Object>v=videos.get(String.valueOf(m.getOrDefault("currentVideoVersionId","")));x.put("publicationApproved",v!=null&&controllerApproved(v));return x;}
    private static boolean isActionableWorthy(Map<String,Object>m){
        if(!Boolean.TRUE.equals(m.get("worthy")))return false;
        String status=String.valueOf(m.getOrDefault("status",""));
        return Set.of("DISCOVERED","VERIFIED","WORTHY").contains(status);
    }
    private static Map<String,Object>publicCopy(Map<String,Object>m){return new LinkedHashMap<>(m);}
    @SuppressWarnings("unchecked") private static Map<String,Object>deepCopyMap(Map<String,Object>m){return Json.object(Json.parse(Json.stringify(m)));}

    private void emit(String type,Map<String,Object>payload){
        if(eventSink==null)return;Map<String,Object>e=new LinkedHashMap<>();e.put("type",type);e.put("timestamp",Instant.now().toString());e.put("payload",payload);try{eventSink.accept(e);}catch(Exception ignored){}
    }

    private void load(){
        if(!Files.isRegularFile(statePath))return;
        try{
            Map<String,Object>root=Json.object(Json.read(statePath));copyMap(root.get("stories"),stories);copyMap(root.get("feeds"),feeds);copyMap(root.get("videos"),videos);
            if(root.get("operations") instanceof Map<?,?>op)for(var entry:op.entrySet())processedOperations.put(String.valueOf(entry.getKey()),String.valueOf(entry.getValue()));
            if(root.get("autoQueue") instanceof Boolean b)autoQueue=b;
            if(root.get("narration") instanceof Map<?,?>){
                try{narration=autonewsroller.tts.VoiceSelection.from(Json.object(root.get("narration")));}
                catch(IllegalArgumentException bad){System.err.println("Ignoring invalid stored narration selection: "+bad.getMessage());}
            }
            if(root.get("safetySettingAudit") instanceof List<?> audit)
                for(Object entry:audit)if(entry instanceof Map<?,?>)safetySettingAudit.add(new LinkedHashMap<>(Json.object(entry)));
            Object scan=root.get("lastScan");if(scan instanceof Map<?,?>)lastScan=new LinkedHashMap<>(Json.object(scan));
            // Migrate global settings only. Never rewrite in-progress claim snapshots.
            boolean safetyMigrated=!(root.get("automaticSafetyScanningEnabled") instanceof Boolean);
            if(root.get("automaticSafetyScanningEnabled") instanceof Boolean master)
                automaticSafetyScanningEnabled=master;
            else{
                automaticSafetyScanningEnabled=!Boolean.FALSE.equals(root.get("contentSafetyScanningEnabled"))
                        &&!Boolean.FALSE.equals(root.get("imageSafetyScanningEnabled"));
                safetySettingAudit.add(Map.of("at",Instant.now().toString(),"actor","settings migration",
                        "event","LEGACY_SCANNER_SETTINGS_MIGRATED","enabled",automaticSafetyScanningEnabled));
            }
            boolean migrated=migrateVideoArchive()||safetyMigrated;
            if(!pairFramingAfterStandard){
                for(Map<String,Object>story:stories.values()){
                    // Legacy STANDARD jobs remain queued or in flight. Only the
                    // not-yet-created follow-up is disabled by the new setting.
                    if(ProductionMode.fromPersisted(story.get("productionMode"))==ProductionMode.STANDARD
                            &&String.valueOf(story.getOrDefault("pairedVideoState","")).startsWith("STANDARD_")){
                        story.remove("pairedVideoState");
                        migrated=true;
                    }
                }
            }
            if(migrated||recoverExpiredLeases(false)+recoverExpiredBiasLeases(false)+recoverExpiredMemeLeases(false)>0)persistQuiet();
        }catch(Exception e){System.err.println("Command center state load failed: "+e.getMessage());}
    }

    private boolean migrateVideoArchive(){
        boolean changed=false;
        Map<String,Map<String,Object>>rebuilt=new LinkedHashMap<>();
        for(var entry:videos.entrySet()){
            Map<String,Object>v=new LinkedHashMap<>(entry.getValue());
            String storyId=String.valueOf(v.getOrDefault("storyId",v.getOrDefault("jobId",entry.getKey())));
            int version=integer(v.get("version"));
            if(version<=0){
                Map<String,Object>story=stories.get(storyId);
                version=story==null?1:Math.max(1,integer(story.get("videoVersion")));
                changed=true;
            }
            String versionId=String.valueOf(v.getOrDefault("versionId",videoVersionId(storyId,version)));
            if(!v.containsKey("storyId")||!v.containsKey("versionId")||!v.containsKey("version"))changed=true;
            v.put("storyId",storyId);v.put("jobId",storyId);v.put("version",version);v.put("versionId",versionId);
            v.putIfAbsent("scrapped",false);v.putIfAbsent("uploaded",false);
            v.putIfAbsent("safetyStatus","NOT_SCANNED");
            rebuilt.put(versionId,v);
        }
        if(!rebuilt.keySet().equals(videos.keySet()))changed=true;
        videos.clear();videos.putAll(rebuilt);

        for(Map<String,Object>story:stories.values()){
            String storyId=String.valueOf(story.getOrDefault("id",""));
            Optional<Map<String,Object>>latest=videos.values().stream()
                    .filter(v->storyId.equals(String.valueOf(v.get("storyId"))))
                    .max(Comparator.comparingInt(v->integer(v.get("version"))));
            if(latest.isEmpty())continue;
            Map<String,Object>v=latest.get();
            int version=integer(v.get("version"));
            String versionId=String.valueOf(v.get("versionId"));
            if(integer(story.get("videoVersion"))!=version||!versionId.equals(String.valueOf(story.getOrDefault("currentVideoVersionId",""))))changed=true;
            story.put("videoVersion",version);story.put("currentVideoVersionId",versionId);
            for(Map<String,Object>x:videos.values())if(storyId.equals(String.valueOf(x.get("storyId"))))x.put("current",x==v);
            if("COMPLETE".equals(String.valueOf(story.get("status")))){
                boolean storyHasPublicationState=story.containsKey("uploadedAt")||story.containsKey("uploadedPlatform")||story.containsKey("uploadHistory")
                        ||story.containsKey("scrappedAt")||story.containsKey("scrapReason")||story.containsKey("scrapHistory");
                if(storyHasPublicationState)copyPublicationState(story,v);
                copyPublicationState(v,story);
            }
        }
        return changed;
    }

    private static void copyMap(Object source,Map<String,Map<String,Object>>target){
        if(!(source instanceof Map<?,?>m))return;
        for(var e:m.entrySet())if(e.getValue() instanceof Map<?,?>)target.put(String.valueOf(e.getKey()),new LinkedHashMap<>(Json.object(e.getValue())));
    }

    private boolean alreadyHandled(String operationId,String identity){
        // A previous required write may have failed after mutating memory.
        // Never acknowledge its retry as completed until state is saved.
        if(stateDirty)persistRequired();
        if(operationId==null||operationId.isBlank())return false;
        if(operationId.length()>128)throw new IllegalArgumentException("Operation ID too long.");
        String previous=processedOperations.get(operationId);
        if(previous!=null&&!previous.equals(identity))throw new IllegalArgumentException("Operation ID reused for a different action.");
        return previous!=null;
    }
    private void remember(String operationId,String identity){
        if(operationId==null||operationId.isBlank())return;
        processedOperations.put(operationId,identity);
        while(processedOperations.size()>2000)processedOperations.remove(processedOperations.keySet().iterator().next());
    }
    private Map<String,Object>persistenceState(){
        Map<String,Object>root=new LinkedHashMap<>();
        root.put("stories",stories);root.put("feeds",feeds);root.put("videos",videos);
        root.put("narration",narration.toMap());root.put("lastScan",lastScan);root.put("autoQueue",autoQueue);root.put("operations",processedOperations);
        root.put("automaticSafetyScanningEnabled",automaticSafetyScanningEnabled);root.put("contentSafetyScanningEnabled",true);root.put("imageSafetyScanningEnabled",automaticSafetyScanningEnabled);root.put("safetySettingAudit",safetySettingAudit);
        return root;
    }
    private void persistRequired(){
        try{
            Json.write(statePath,persistenceState());
            // A successful HTTP claim/completion acknowledgement must not
            // outrun persistence of the controller's authoritative state.
            try(java.nio.channels.FileChannel channel=java.nio.channels.FileChannel.open(
                    statePath,StandardOpenOption.WRITE)){channel.force(true);}
            stateDirty=false;
        }
        catch(java.io.IOException e){stateDirty=true;throw new java.io.UncheckedIOException("Command Center state could not be saved",e);}
    }
    private void persistQuiet(){
        try{Json.write(statePath,persistenceState());stateDirty=false;}
        catch(Exception e){stateDirty=true;System.err.println("Command center state save failed: "+e.getMessage());}
    }
}
