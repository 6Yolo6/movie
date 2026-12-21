package com.gying.movie.service.impl;

import com.ibm.icu.text.BreakIterator;
import com.gying.movie.utils.IcuPool;
import java.text.Normalizer;
import java.util.*;
import static com.gying.movie.service.impl.CatalogRecommendationEngine.*;

/** Inverted BM25 index with an explicit bilingual concept lexicon; no generated films or scores. */
public final class CatalogTextIndex {
    public static final String VERSION="icu-bm25-concepts-v1";
    private static final Set<String> STOP=Set.of("的","了","和","与","在","是","有","一个","一部","一些","这","那","想","看","找","相关","film","movie","the","a","an","and","of","in","with","to","for","故事","讲述","包含","讲","偏","about");
    private static final Set<String> RECALL_STOP=Set.of("电影","影片","影视","片子","部","人","别人","先","给","我","我们","大家","推荐","查","一下","找找","给我");
    private static final List<List<String>> CONCEPTS=List.of(
            List.of("烧脑","时间循环","时间悖论","记忆","梦境","mind-bending"),
            List.of("太空","宇宙","星际","航天","宇航员","space","interstellar"),
            List.of("穿越","时间旅行","时间循环","时空","time travel"),
            List.of("人工智能","机器人","android","artificial intelligence"),
            List.of("末日","灾难","毁灭","apocalypse","disaster"),
            List.of("复仇","报仇","revenge"),List.of("治愈","温暖","温情","heartwarming"),
            List.of("侦探","破案","探案","detective"),List.of("外星人","外星","alien"),
            List.of("成长","青春","coming of age"),List.of("丧尸","僵尸","zombie"),
            List.of("抢劫","盗窃","劫案","heist"),List.of("生存","求生","survival"),
            List.of("悬疑","mystery"),List.of("科幻","sci-fi","science fiction"),
            List.of("爱情","romance"),List.of("喜剧","comedy"),List.of("恐怖","horror")
    );
    public record Hit(Film movie,double score,List<String> reasons,String snippet) { }
    private static final class MutablePosting {
        int[] docs = new int[4];
        float[] freqs = new float[4];
        int size;

        void add(int docId, float freq) {
            if (size == docs.length) {
                int nextLen = docs.length * 2;
                docs = Arrays.copyOf(docs, nextLen);
                freqs = Arrays.copyOf(freqs, nextLen);
            }
            docs[size] = docId;
            freqs[size] = freq;
            size++;
        }
    }
    private record CsrPostings(String[] terms, int[] offsets, int[] allDocs, float[] allFreqs) { }
    private final List<Film> films;
    private final CsrPostings postings;
    private final float[] lengths;
    private final double averageLength;
    public CatalogTextIndex(List<Film> catalog) {
        films=List.copyOf(catalog);
        Map<String,MutablePosting> buckets=new HashMap<>();
        lengths=new float[films.size()];
        double total=0;
        Map<String,Double> terms=new HashMap<>();
        long totalPostings=0;
        for(int i=0;i<films.size();i++) {
            Film f=films.get(i);terms.clear();
            add(terms,f.titleCn(),4);add(terms,f.titleEn(),4);add(terms,f.aliases(),3);add(terms,f.seriesName(),3);
            add(terms,String.join(" ",f.genres()),2);add(terms,String.join(" ",f.directors()),2);add(terms,String.join(" ",f.actors()),1.5);add(terms,f.summary(),1);
            double docLen=0;
            for(var entry:terms.entrySet()) {
                String term=entry.getKey();
                float freq=entry.getValue().floatValue();
                docLen+=freq;
                MutablePosting bucket=buckets.get(term);
                if(bucket==null) {
                    bucket=new MutablePosting();
                    buckets.put(term,bucket);
                }
                bucket.add(i,freq);
                totalPostings++;
            }
            lengths[i]=(float)docLen;total+=docLen;
        }
        String[] sortedTerms=buckets.keySet().toArray(new String[0]);
        Arrays.sort(sortedTerms);
        int[] offsets=new int[sortedTerms.length+1];
        int totalEntries=Math.toIntExact(totalPostings);
        int[] allDocs=new int[totalEntries];
        float[] allFreqs=new float[totalEntries];
        int cursor=0;
        for(int termIndex=0;termIndex<sortedTerms.length;termIndex++) {
            offsets[termIndex]=cursor;
            MutablePosting bucket=buckets.get(sortedTerms[termIndex]);
            int count=bucket.size;
            System.arraycopy(bucket.docs,0,allDocs,cursor,count);
            System.arraycopy(bucket.freqs,0,allFreqs,cursor,count);
            cursor+=count;
        }
        offsets[sortedTerms.length]=cursor;
        postings=new CsrPostings(sortedTerms,offsets,allDocs,allFreqs);
        averageLength=films.isEmpty()?1:Math.max(1,total/films.size());
    }
    private CatalogTextIndex(CatalogTextIndex source,List<Film> catalog) {
        films=List.copyOf(catalog);postings=source.postings;lengths=source.lengths;averageLength=source.averageLength;
    }
    public CatalogTextIndex forCatalogView(List<Film> catalog) {
        if(films.equals(catalog))return this;
        if(films.size()!=catalog.size())return new CatalogTextIndex(catalog);
        for(int index=0;index<films.size();index++) {
            Film original=films.get(index),view=catalog.get(index);
            if(!Objects.equals(original.id(),view.id())
                    ||!sameText(original.titleCn(),view.titleCn())||!sameText(original.titleEn(),view.titleEn())
                    ||!sameText(original.aliases(),view.aliases())||!sameText(original.seriesName(),view.seriesName())
                    ||!sameText(original.summary(),view.summary())
                    ||!String.join(" ",original.genres()).equals(String.join(" ",view.genres()))
                    ||!String.join(" ",original.directors()).equals(String.join(" ",view.directors()))
                    ||!String.join(" ",original.actors()).equals(String.join(" ",view.actors())))return new CatalogTextIndex(catalog);
        }
        return new CatalogTextIndex(this,catalog);
    }
    private static boolean sameText(String original,String view) {
        return Objects.toString(original,"").equals(Objects.toString(view,""));
    }
    private static void add(Map<String,Double> target,String text,double weight) { tokens(text).forEach(term->target.merge(term,weight,Double::sum)); }
    public static List<String> tokens(String input) {
        String text=Normalizer.normalize(Objects.toString(input,""),Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        if(text.length()>6000)text=text.substring(0,6000);
        final String normalized=text;
        List<String> result=IcuPool.withChineseWordBreaker(iterator -> {
            List<String> out=new ArrayList<>();
            iterator.setText(normalized);
            int start=iterator.first();
            for(int end=iterator.next();end!=BreakIterator.DONE;start=end,end=iterator.next()) {
                String token=normalized.substring(start,end).trim();
                if(token.codePoints().anyMatch(Character::isLetterOrDigit)&&!STOP.contains(token))out.add(token);
            }
            return out;
        });
        for(int i=0;i<CONCEPTS.size();i++) {
            boolean found=false;for(String value:CONCEPTS.get(i))if(text.contains(value)){found=true;break;}
            if(found)result.add("concept:"+i);
        }
        return result;
    }
    public List<Hit> search(NaturalMovieQuery.Plan plan) {
        Set<String> terms=new TreeSet<>(tokens(plan.text()));Map<Integer,Double> scores=new HashMap<>();
        Map<Integer,Set<String>> matchedTerms=new HashMap<>();
        String[] indexTerms=postings.terms();
        int[] offsets=postings.offsets();
        int[] allDocs=postings.allDocs();
        float[] allFreqs=postings.allFreqs();
        for(String term:terms) {
            int termIndex=Arrays.binarySearch(indexTerms,term);
            if(termIndex<0)continue;
            int start=offsets[termIndex];
            int end=offsets[termIndex+1];
            int df=end-start;
            double idf=Math.log(1+(films.size()-df+.5)/(df+.5));
            boolean isConcept=term.startsWith("concept:");
            for(int idx=start;idx<end;idx++) {
                int docId=allDocs[idx];
                float freq=allFreqs[idx];
                double contribution=idf*freq*2.2/(freq+1.2*(.25+.75*lengths[docId]/averageLength));
                if(isConcept)contribution*=.65;
                scores.merge(docId,contribution,Double::sum);
                matchedTerms.computeIfAbsent(docId,k->new HashSet<>()).add(term);
            }
        }
        Map<String,Set<String>> conceptCoverage=new HashMap<>();
        for(String term:terms)if(term.startsWith("concept:")) {
            Set<String> aliases=new HashSet<>();for(String phrase:CONCEPTS.get(Integer.parseInt(term.substring(8))))aliases.addAll(tokens(phrase));
            aliases.retainAll(terms);conceptCoverage.put(term,Set.copyOf(aliases));
        }
        List<Hit> result=new ArrayList<>();
        if(terms.isEmpty()) {
            for(int i=0;i<films.size();i++) {
                Film f=films.get(i);if(!plan.constraints().matches(f))continue;
                List<String> reasons=plan.structured()?List.of("符合本次已识别的筛选条件"):List.of();
                result.add(new Hit(f,0D,reasons,snippet(f.summary(),List.of())));
            }
        } else for(var entry:scores.entrySet()) {
            int i=entry.getKey();
            Film f=films.get(i);if(!plan.constraints().matches(f))continue;
            Set<String> docTerms=matchedTerms.getOrDefault(i,Set.of());
            Set<String> covered=new HashSet<>(terms);covered.retainAll(docTerms);
            for(var concept:conceptCoverage.entrySet())if(docTerms.contains(concept.getKey()))covered.addAll(concept.getValue());
            if(entry.getValue()==0||covered.size()/(double)terms.size()<.60)continue;
            List<String> reasons=new ArrayList<>();
            List<String> direct=terms.stream().filter(t->!t.startsWith("concept:")&&docTerms.contains(t)).limit(4).toList();
            if(!direct.isEmpty())reasons.add("影片资料命中："+String.join("、",direct));
            for(String term:terms)if(term.startsWith("concept:")&&docTerms.contains(term)) {
                int concept=Integer.parseInt(term.substring(8));String evidence=CONCEPTS.get(concept).stream().filter(v->(Objects.toString(f.summary(),"")+" "+f.title()+" "+Objects.toString(f.aliases(),"")+" "+String.join(" ",f.genres())).toLowerCase(Locale.ROOT).contains(v)).findFirst().orElse("");
                if(!evidence.isBlank())reasons.add("主题匹配："+CONCEPTS.get(concept).get(0)+"（资料包含“"+evidence+"”）");
            }
            if(reasons.isEmpty())reasons.add("影片资料命中本次检索词");
            if(plan.structured())reasons.add("符合本次已识别的筛选条件");
            result.add(new Hit(f,entry.getValue(),List.copyOf(reasons),snippet(f.summary(),direct)));
        }
        result.sort(Comparator.comparingDouble(Hit::score).reversed().thenComparing(Comparator.comparingDouble((Hit h)->h.movie().rating()).reversed()).thenComparing(h->h.movie().id()));
        return List.copyOf(result);
    }
    /** Candidate recall uses extracted topic text, never unknown conditions or dialogue instructions. */
    public List<Hit> recall(String topic,java.util.function.Predicate<Film> eligible,int limit) {
        Set<String> terms=new TreeSet<>(tokens(topic));terms.removeAll(RECALL_STOP);
        if(terms.isEmpty())return List.of();
        Map<Integer,Double> scores=new HashMap<>();
        Map<Integer,Set<String>> matchedTerms=new HashMap<>();
        String[] indexTerms=postings.terms();
        int[] offsets=postings.offsets();
        int[] allDocs=postings.allDocs();
        float[] allFreqs=postings.allFreqs();
        for(String term:terms) {
            int termIndex=Arrays.binarySearch(indexTerms,term);
            if(termIndex<0)continue;
            int start=offsets[termIndex];
            int end=offsets[termIndex+1];
            int df=end-start;
            double idf=Math.log(1+(films.size()-df+.5)/(df+.5));
            boolean isConcept=term.startsWith("concept:");
            for(int idx=start;idx<end;idx++) {
                int docId=allDocs[idx];
                float freq=allFreqs[idx];
                double contribution=idf*freq*2.2/(freq+1.2*(.25+.75*lengths[docId]/averageLength));
                scores.merge(docId,isConcept?contribution*.65:contribution,Double::sum);
                if(!isConcept)matchedTerms.computeIfAbsent(docId,k->new HashSet<>()).add(term);
            }
        }
        List<Hit> hits=new ArrayList<>();
        scores.forEach((id,score)->{Film f=films.get(id);if(!eligible.test(f))return;
            Set<String> docTerms=matchedTerms.getOrDefault(id,Set.of());
            List<String> direct=terms.stream().filter(t->!t.startsWith("concept:")&&docTerms.contains(t)).limit(4).toList();
            hits.add(new Hit(f,score,direct.isEmpty()?List.of("主题词召回，需核对剧情"):List.of("资料关键词："+String.join("、",direct)),snippet(f.summary(),direct)));
        });
        hits.sort(Comparator.comparingDouble(Hit::score).reversed().thenComparing(h->h.movie().id()));
        return List.copyOf(hits.subList(0,Math.min(Math.max(1,limit),hits.size())));
    }
    private static String snippet(String text,List<String> terms) {
        text=Objects.toString(text,"");int position=0;
        for(String term:terms){int p=text.toLowerCase(Locale.ROOT).indexOf(term);if(p>=0){position=Math.max(0,p-35);break;}}
        int end=Math.min(text.length(),position+180);return (position>0?"…":"")+text.substring(position,end)+(end<text.length()?"…":"");
    }
}
