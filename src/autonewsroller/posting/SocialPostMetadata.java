package autonewsroller.posting;

import autonewsroller.config.NewsConfig;
import java.net.URI;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Version-local metadata only. Never consult a current story cluster or call an LLM. */
public final class SocialPostMetadata {
    private SocialPostMetadata(){}
    private static Map<?,?> map(Object o){return o instanceof Map<?,?> m?m:Map.of();}
    private static String text(Map<?,?> m,String key){Object v=m.get(key);return v==null?"":v.toString();}
    private static List<Map<?,?>> rows(Object o){List<Map<?,?>> r=new ArrayList<>();if(o instanceof List<?> l)for(Object v:l)if(v instanceof Map<?,?> m)r.add(m);return r;}
    private static String clean(String s){return s.replaceAll("[\\p{Z}\\s]+"," ").strip();}
    private static String headline(String s){return clean(s.replace("&quot;","\"").replace("&#39;","'").replace("&apos;","'").replace("&nbsp;"," ").replace("&lt;","<").replace("&gt;",">").replace("&amp;","&"));}
    private static String safeUrl(String s){try{URI u=URI.create(s);return u.getHost()!=null&&u.getUserInfo()==null&&("https".equalsIgnoreCase(u.getScheme())||"http".equalsIgnoreCase(u.getScheme()))?s:"";}catch(RuntimeException e){return "";}}
    private static String date(String s){try{return LocalDate.parse(s).toString();}catch(RuntimeException e){return "";}}
    private static int count(String s){return s.codePointCount(0,s.length());}
    private static String urlKey(String s){
        if(s.isBlank())return "";
        URI u=URI.create(s);
        String q=u.getRawQuery();
        String kept=q==null?"":Arrays.stream(q.split("&")).filter(k->!k.toLowerCase(Locale.ROOT).matches("(?:utm_[^=]*|fbclid|gclid|mc_cid|mc_eid)(?:=.*)?")).reduce((a,b)->a+"&"+b).orElse("");
        return u.getScheme().toLowerCase(Locale.ROOT)+"://"+u.getRawAuthority().toLowerCase(Locale.ROOT)+u.getRawPath()+(kept.isEmpty()?"":"?"+kept);
    }
    private static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("MMM. d, uuuu",Locale.ENGLISH);
    private record Citation(String articleId,String publisher,String articleTitle,String url,String canonicalUrl,String publicationDate,String author,boolean primary,int tier){
        boolean complete(){return !publisher.isBlank()&&!articleTitle.isBlank()&&!url.isBlank()&&!publicationDate.isBlank();}
        String line(boolean full){
            String line=(publisher.isBlank()?"Source identity unavailable":publisher)+", \""+(articleTitle.isBlank()?"Original headline unavailable":articleTitle)+"\" ("+(publicationDate.isBlank()?"Publication date unavailable":DATE.format(LocalDate.parse(publicationDate)))+")";
            return full?line+"\n"+(url.isBlank()?"Source link unavailable":url):line;
        }
        Map<String,Object> toMap(){
            Map<String,Object> m=new LinkedHashMap<>();m.put("articleId",articleId);m.put("publisher",publisher);m.put("articleTitle",articleTitle);m.put("url",url);m.put("canonicalUrl",canonicalUrl);m.put("publicationDate",publicationDate);m.put("author",author);m.put("authoritativePrimary",primary);m.put("sourceTrustTier",tier);return m;
        }
    }
    private static Citation citation(Map<?,?> selected,List<Map<?,?>> saved){
        Map<?,?> original=selected;
        for(Map<?,?> s:saved)if(!text(selected,"url").isBlank()&&text(selected,"url").equals(text(s,"url"))&&text(selected,"headline").equals(text(s,"headline"))){original=s;break;}
        String title=text(selected,"headline");if(title.isBlank())title=text(selected,"articleTitle");
        int tier=original.get("trustTier") instanceof Number n?n.intValue():3;
        return new Citation(text(original,"articleId"),clean(text(selected,"publisher")),headline(title),safeUrl(text(selected,"url")),safeUrl(text(original,"canonicalUrl")),date(text(original,"publicationDate")),clean(text(original,"author")),Boolean.TRUE.equals(original.get("authoritativePrimary")),tier);
    }
    private static List<Citation> citations(List<Map<?,?>> selected,List<Map<?,?>> saved){
        List<Citation> ordered=selected.stream().map(s->citation(s,saved)).sorted(Comparator.comparing(Citation::primary).reversed().thenComparingInt(Citation::tier).thenComparing(Citation::complete,Comparator.reverseOrder()).thenComparing(Citation::publisher).thenComparing(Citation::articleTitle).thenComparing(Citation::url).thenComparing(Citation::articleId).thenComparing(Citation::publicationDate)).toList();
        Set<String> ids=new HashSet<>(),urls=new HashSet<>();List<Citation> out=new ArrayList<>();
        for(Citation c:ordered){String u=urlKey(c.url()),k=urlKey(c.canonicalUrl());if((!c.articleId().isBlank()&&ids.contains(c.articleId()))||(!u.isBlank()&&urls.contains(u))||(!k.isBlank()&&urls.contains(k)))continue;
            if(!c.articleId().isBlank())ids.add(c.articleId());if(!u.isBlank())urls.add(u);if(!k.isBlank())urls.add(k);out.add(c);}
        return out;
    }
    private static String bibliography(List<Citation> citations,boolean links){return String.join("\n",citations.stream().map(c->c.line(links)).toList());}
    private static String description(String summary,String question,String sources,String disclosure,List<String> tags){
        return String.join("\n\n",List.of(summary,question,sources.isBlank()?"Sources: unavailable":"Sources:\n"+sources,disclosure,String.join(" ",tags)).stream().filter(s->!s.isBlank()).toList());
    }
    private static String shortSummary(String narration,String fallback){
        if(narration.isBlank())return fallback;
        java.text.BreakIterator it=java.text.BreakIterator.getSentenceInstance(Locale.ENGLISH);it.setText(narration);
        int start=it.first(),end;StringBuilder out=new StringBuilder();
        while((end=it.next())!=java.text.BreakIterator.DONE){String sentence=clean(narration.substring(start,end));if(count(out.toString()+" "+sentence)>420)break;if(!sentence.isBlank()){if(out.length()>0)out.append(' ');out.append(sentence);}start=end;if(count(out.toString())>=180)break;}
        return out.isEmpty()?fallback:out.toString();
    }
    public static Map<String,Object> build(Map<?,?> sidecar,NewsConfig cfg){
        String mode=text(sidecar,"productionMode");if(mode.isBlank())mode="STANDARD";
        Map<?,?> script=map(sidecar.get("script"));String h=clean(text(script,"headline"));
        List<Map<?,?>> saved=rows(sidecar.get("sources")),selected=new ArrayList<>();String scope="PRODUCTION_INPUTS";
        if("FRAMING_EXPOSURE".equals(mode)){selected.addAll(rows(map(sidecar.get("framingEvidence")).get("articles")));scope="ANALYZED_ARTICLE";}
        else if("MEME_RAGEBAIT".equals(mode)){
            Map<?,?> brief=map(map(sidecar.get("memeEvidence")).get("briefing"));selected.addAll(rows(brief.get("articles")));
            Set<String> urls=new HashSet<>();for(String key:List.of("supportedFacts","disputedClaims"))for(Map<?,?> f:rows(brief.get(key)))if(f.get("sources") instanceof List<?> l)for(Object u:l)urls.add(String.valueOf(u));
            for(Map<?,?> s:saved)if(urls.contains(text(s,"url")))selected.add(s);
        }else if("STANDARD".equals(mode))selected.addAll(saved);
        List<Citation> cs=citations(selected,saved);List<String>warnings=new ArrayList<>();
        String status=cs.isEmpty()?"UNAVAILABLE":cs.stream().allMatch(Citation::complete)?"COMPLETE":"INCOMPLETE";
        if(!"COMPLETE".equals(status))warnings.add("Saved source metadata is incomplete or unavailable. Publication dates are never inferred from discovery dates.");
        if("PRODUCTION_INPUTS".equals(scope))warnings.add("Sources supplied to production; exact script-to-claim usage is not established. Syndicated reports are not necessarily independent.");
        String summary="FRAMING_EXPOSURE".equals(mode)?"Editorial interpretation of the cited article's wording and framing. "+h:"MEME_RAGEBAIT".equals(mode)?"Satirical commentary; fictional elements are not factual reporting. "+h:shortSummary(text(script,"narration"),h);
        String disclosure="";
        if(!text(sidecar,"aiDisclosure").isBlank()){
            boolean generated=sidecar.get("comfyImagesGenerated") instanceof Number n&&n.intValue()>0;
            if(sidecar.get("imageSources") instanceof List<?> l)generated|=l.stream().anyMatch(x->text(map(x),"type").contains("comfyui-generated"));
            disclosure=generated?"AI-generated narration and editorial illustrations; illustrations are not actual footage.":"AI-generated narration and editorial graphics; graphics are not actual footage.";
        }
        if(disclosure.isBlank())warnings.add("Production disclosure unavailable");
        if(h.isBlank())warnings.add("Approved headline unavailable");
        int titleLimit=Math.max(1,cfg.getInt("socialPostTitleMaxLength",150)),limit=Math.max(1,cfg.getInt("socialPostDescriptionMaxLength",2200));
        List<String> pubs=cs.stream().map(Citation::publisher).filter(s->!s.isBlank()).distinct().limit(2).toList();
        String title=h;if(cfg.getBool("socialPostTitleSourceAttribution",true)&&!pubs.isEmpty()){title=h+" | "+String.join(", ",pubs);if(count(title)>titleLimit&&pubs.size()>1)title=h+" | "+pubs.get(0);}
        String question=cfg.getBool("socialPostEngagementQuestionEnabled",false)&&"STANDARD".equals(mode)?"What context would help you understand this report?":"";
        List<String>tags=new ArrayList<>();if(cfg.getBool("socialPostHashtagsEnabled",true)){tags.add("#News");if("FRAMING_EXPOSURE".equals(mode))tags.add("#MediaAnalysis");if("MEME_RAGEBAIT".equals(mode))tags.add("#Satire");tags.addAll(cfg.csv("socialPostBrandHashtags",""));}
        tags=new ArrayList<>(tags.stream().filter(t->t.matches("#[\\p{L}\\p{N}_]+")).distinct().limit(Math.max(0,cfg.getInt("socialPostMaxHashtags",5))).toList());
        String compact=bibliography(cs,false),full=bibliography(cs,true);
        String unrestricted=description(summary,question,full,disclosure,tags);
        boolean fullMode="full".equalsIgnoreCase(cfg.get("socialPostCitationFormat","compact"));
        String selectedText=description(summary,question,fullMode?full:compact,disclosure,tags);
        while(count(selectedText)>limit&&!tags.isEmpty()){tags.remove(tags.size()-1);selectedText=description(summary,question,fullMode?full:compact,disclosure,tags);}
        if(count(selectedText)>limit&&!question.isBlank()){question="";selectedText=description(summary,question,fullMode?full:compact,disclosure,tags);}
        if(count(selectedText)>limit&&"STANDARD".equals(mode)&&!h.isBlank()&&count(h)<count(summary)){summary=h;selectedText=description(summary,question,fullMode?full:compact,disclosure,tags);}
        if(count(selectedText)>limit&&fullMode){fullMode=false;selectedText=description(summary,question,compact,disclosure,tags);}
        boolean titleOverflow=count(title)>titleLimit,overflow=count(selectedText)>limit;
        if(titleOverflow)warnings.add("Title exceeds configured limit; no unsafe truncation");
        if(overflow)warnings.add("Essential citation text exceeds configured limit; nothing omitted");
        Map<String,Object> m=new LinkedHashMap<>();
        m.put("schemaVersion",1);m.put("storyId",text(sidecar,"storyId"));m.put("productionMode",mode);m.put("title",title);m.put("summary",summary);m.put("engagementQuestion",question);m.put("description",selectedText);m.put("compactDescription",description(summary,question,compact,disclosure,tags));m.put("fullDescription",unrestricted);m.put("citationText",compact);m.put("fullCitationText",full);m.put("citations",cs.stream().map(Citation::toMap).toList());m.put("hashtags",List.copyOf(tags));m.put("citationStatus",status);m.put("attributionScope",scope);m.put("citationFormat",fullMode?"full":"compact");m.put("warnings",List.copyOf(warnings));m.put("titleCharacters",count(title));m.put("descriptionCharacters",count(selectedText));m.put("titleLimit",titleLimit);m.put("descriptionLimit",limit);m.put("titleOverflow",titleOverflow);m.put("descriptionOverflow",overflow);m.put("postingMetadataReady","COMPLETE".equals(status)&&!titleOverflow&&!overflow&&!h.isBlank()&&!disclosure.isBlank());m.put("generatedAt",text(sidecar,"generatedTimestamp"));m.put("factPackageHash",text(sidecar,"factPackageHash"));m.put("scriptHash",text(sidecar,"scriptHash"));return m;
    }
}
