package autonewsroller.posting;
import autonewsroller.config.NewsConfig;
import java.util.*;
public final class SocialPostMetadataSelfTest {
    private static int checks;
    private static void ok(boolean b){if(!b)throw new AssertionError("Posting check "+(checks+1));checks++;}
    public static void main(String[] args){
        NewsConfig cfg=new NewsConfig();
        Map<String,Object> a=new LinkedHashMap<>(Map.of("publisher","Example Wire","headline","Économie &amp; marchés","url","https://example.org/a?utm_source=rss","canonicalUrl","https://example.org/a","publicationDate","2026-11-28","articleId","a"));
        Map<String,Object> b=new LinkedHashMap<>(a);b.put("url","https://example.org/a");b.put("articleId","b");
        Map<String,Object> side=new LinkedHashMap<>();side.put("productionMode","STANDARD");side.put("script",Map.of("headline","Markets change","narration","Markets change today. The report gives additional context."));side.put("sources",List.of(a,b));side.put("aiDisclosure","AI narration");side.put("comfyImagesGenerated",2);
        Map<String,Object> m=SocialPostMetadata.build(side,cfg);
        ok("COMPLETE".equals(m.get("citationStatus")));ok(Boolean.TRUE.equals(m.get("postingMetadataReady")));ok(((List<?>)m.get("citations")).size()==1);
        ok(m.get("title").equals("Markets change | Example Wire"));ok(m.get("citationText").toString().contains("Économie & marchés"));ok(m.get("citationText").toString().contains("Nov. 28, 2026"));ok(m.get("fullDescription").toString().contains("https://example.org/a"));ok(!m.get("description").toString().contains("https://"));ok(m.get("description").toString().contains("AI-generated narration and editorial illustrations"));ok(m.equals(SocialPostMetadata.build(side,cfg)));
        cfg.set("socialPostDescriptionMaxLength","10");m=SocialPostMetadata.build(side,cfg);ok(Boolean.TRUE.equals(m.get("descriptionOverflow")));ok(!Boolean.TRUE.equals(m.get("postingMetadataReady")));ok(m.get("description").toString().contains("Économie & marchés"));
        cfg.set("socialPostDescriptionMaxLength","2200");
        a.remove("publicationDate");a.put("publishedAt","2026-11-28T00:00:00Z");a.put("url","javascript:alert(1)");side.put("sources",List.of(a));
        m=SocialPostMetadata.build(side,cfg);ok(m.get("citationText").toString().contains("Publication date unavailable"));ok("INCOMPLETE".equals(m.get("citationStatus")));ok(!m.get("fullDescription").toString().contains("javascript:"));
        side.put("productionMode","FRAMING_EXPOSURE");side.put("framingEvidence",Map.of("articles",List.of(b)));m=SocialPostMetadata.build(side,cfg);ok(((List<?>)m.get("citations")).size()==1);ok(m.get("description").toString().contains("Editorial interpretation"));
        side.put("productionMode","MEME_RAGEBAIT");side.put("memeEvidence",Map.of("briefing",Map.of("articles",List.of(b))));m=SocialPostMetadata.build(side,cfg);ok(m.get("description").toString().contains("Satirical commentary"));
        ok("UNAVAILABLE".equals(SocialPostMetadata.build(Map.of(),cfg).get("citationStatus")));
        System.out.println("SocialPostMetadataSelfTest: "+checks+" passed");
    }
}
