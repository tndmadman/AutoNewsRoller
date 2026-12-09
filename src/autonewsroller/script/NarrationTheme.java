package autonewsroller.script;

/** Operator-selected writing style; never changes evidence or production mode. */
public enum NarrationTheme {
    DEFAULT_NEWS("default-news"),
    DYSTOPIAN_INVESTIGATIVE("dystopian-investigative");

    public static final String REVISION="narration-theme-v1";
    private final String id;
    NarrationTheme(String id){this.id=id;}
    public String id(){return id;}
    public static NarrationTheme parse(String id){
        for(var theme:values())if(theme.id.equals(id))return theme;
        throw new IllegalArgumentException("Unsupported narration theme: "+id);
    }
    public String fingerprint(){return this==DEFAULT_NEWS?"":("|"+REVISION+"|"+id);}
    public String apply(String systemPrompt,boolean satire){
        if(this==DEFAULT_NEWS)return systemPrompt;
        return systemPrompt+"""

EDITORIAL WRITING STYLE — DYSTOPIAN INVESTIGATIVE COMMENTARY:
Use controlled intensity, economical sentences, deliberate cadence and a calm,
serious investigative voice. Create tension through the actual documented event,
its evidenced consequences, contradictions, incentives or institutional decisions.
Use measured, restrained skepticism where warranted, not automatic suspicion.
Distinguish facts, attributed allegations, documented uncertainty and interpretation.
Do not presume wrongdoing, corruption, hidden coordination, motive, or systemic
failure. Do not add unsupported causal connections, conspiracies, threats,
dehumanization, calls for violence, or audience mobilization. Do not scapegoat
groups or infer wrongdoing from identity. Do not imitate a named actor or copy
movie dialogue. Do not add fictional events, dramatic stage directions, new
facts, or unsupported conclusions for atmosphere.
All existing factual boundaries, attribution requirements, locked openings,
word limits, output schema and production-mode requirements remain mandatory.
If the evidence does not support institutional criticism, report it plainly.
"""+(satire?"""
For satire only, use a dry, deadpan investigative delivery while retaining the
source-specific joke, clearly signaled hyperbole, and final payoff. Do not turn
the meme into a serious factual exposé or sacrifice its existing comedy contract.
""":"");
    }
}
