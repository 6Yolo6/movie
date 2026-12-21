package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.gying.movie.utils.BackgroundRefreshExecutor;
import com.gying.movie.utils.IcuPool;
import com.gying.movie.utils.JsonStringListParser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import java.text.Normalizer;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import static com.gying.movie.service.impl.CatalogRecommendationEngine.*;

/** Deterministic execution of validated plans against public, active catalog metadata. */
@Service
public class CatalogResearchService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CatalogResearchService.class);
    private static final long DATASET_TTL_MS = 60_000L;
    private static final long DATASET_MAX_STALE_MS = 300_000L;
    private static final long DATASET_RETRY_BACKOFF_MS = 15_000L;
    private static final long DATASET_IDLE_TTL_NANOS = TimeUnit.MINUTES.toNanos(20);
    private final JdbcTemplate jdbc;private final ObjectMapper mapper;
    private final Object datasetLock = new Object();
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private volatile Dataset cached;private volatile long refreshed;
    private volatile long lastAccessNanos;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private CatalogSnapshotService sharedCatalog;
    /** A snapshot owns its lazy indexes; replacing it also invalidates every derived cache. */
    static final class Dataset {
        final List<ObjectNode> docs;
        final List<Film> films;
        final Map<String,ObjectNode> byId;
        final Map<String,Film> filmById;
        final String watermark;
        final CatalogSnapshotService.Snapshot shared;
        private volatile CatalogTextIndex lexical;
        private volatile PeopleDictionary actors,directors;
        Dataset(List<ObjectNode> docs,List<Film> films,Map<String,ObjectNode> byId,Map<String,Film> filmById,String watermark){
            this.docs=docs;this.films=films;this.byId=byId;this.filmById=filmById;this.watermark=watermark;this.shared=null;
        }
        Dataset(CatalogSnapshotService.Snapshot shared){
            this.shared=shared;this.docs=shared.documents();this.films=shared.researchFilms();this.filmById=shared.researchFilmById();this.watermark=null;
            Map<String,ObjectNode> ids=new HashMap<>();for(ObjectNode document:docs)ids.put(document.path("id").asText(),document);this.byId=Map.copyOf(ids);
        }
        synchronized CatalogTextIndex lexical(){
            if(shared!=null)return shared.researchText();
            if(lexical==null)lexical=new CatalogTextIndex(films);
            return lexical;
        }
        synchronized PeopleDictionary people(String field){
            if(field.equals("actors")){
                if(actors==null)actors=PeopleDictionary.build(films,field);
                return actors;
            }
            if(directors==null)directors=PeopleDictionary.build(films,field);
            return directors;
        }
    }
    private record PeopleDictionary(SortedMap<String,String> exact,List<Map.Entry<String,String>> literal){
        static PeopleDictionary build(List<Film> films,String field){
            // Deduplicate repeated cast names before ICU normalization, preserving the first catalog spelling.
            Set<String> names=new LinkedHashSet<>();
            for(Film film:films)names.addAll(field.equals("actors")?film.actors():film.directors());
            SortedMap<String,String> exact=new TreeMap<>(),literal=new TreeMap<>();
            Map<String,Set<String>> aliases=new TreeMap<>();
            for(String name:names){
                String normalized=key(name);exact.putIfAbsent(normalized,name);
                if(normalized.length()<2)continue;
                literal.putIfAbsent(normalized,name);
                String[] parts=name.split("[·•]");
                if(parts.length>1){
                    String alias=key(parts[parts.length-1]);
                    if(alias.length()>=2)aliases.computeIfAbsent(alias,k->new TreeSet<>()).add(name);
                }
            }
            aliases.forEach((alias,values)->{if(values.size()==1)literal.putIfAbsent(alias,values.iterator().next());});
            List<Map.Entry<String,String>> ordered=new ArrayList<>();
            literal.forEach((word,name)->ordered.add(Map.entry(word,name)));
            ordered.sort(Comparator.comparingInt((Map.Entry<String,String> e)->e.getKey().length()).reversed());
            return new PeopleDictionary(Collections.unmodifiableSortedMap(exact),List.copyOf(ordered));
        }
    }
    public CatalogResearchService(JdbcTemplate jdbc,ObjectMapper mapper){this.jdbc=jdbc;this.mapper=mapper;}
    public static String key(String text){return IcuPool.toSimplified(Normalizer.normalize(Objects.toString(text,""),Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\s]",""));}
    private static final Map<String,String> REGION_EQUIVALENTS=new HashMap<>(),LANGUAGE_EQUIVALENTS=new HashMap<>();
    private static void alias(Map<String,String> map,String code,String... names){map.put(key(code),code);for(String name:names)map.put(key(name),code);}
    static{
        // Sources use English names, localized names and ISO codes; normalize by field.
        for(String code:Locale.getISOCountries()){
            Locale region=new Locale("",code);String canonical=code.toLowerCase(Locale.ROOT);
            alias(REGION_EQUIVALENTS,canonical,region.getISO3Country(),region.getDisplayCountry(Locale.ENGLISH),region.getDisplayCountry(Locale.SIMPLIFIED_CHINESE));
        }
        for(String code:Locale.getISOLanguages()){
            Locale language=new Locale(code);alias(LANGUAGE_EQUIVALENTS,code,language.getISO3Language(),language.getDisplayLanguage(Locale.ENGLISH),language.getDisplayLanguage(Locale.SIMPLIFIED_CHINESE));
        }
        alias(REGION_EQUIVALENTS,"cn","国产","大陆","中国大陆","中国","China");
        alias(REGION_EQUIVALENTS,"us","美国","United States of America","United States","USA");
        alias(REGION_EQUIVALENTS,"gb","英国","United Kingdom","UK");
        alias(REGION_EQUIVALENTS,"kr","韩国","South Korea");
        alias(REGION_EQUIVALENTS,"hk","香港","Hong Kong");alias(REGION_EQUIVALENTS,"tw","台湾","Taiwan");
        alias(LANGUAGE_EQUIVALENTS,"zh","国语","普通话","汉语普通话","中文","Mandarin","Chinese");
        alias(LANGUAGE_EQUIVALENTS,"yue","粤语","Cantonese");
    }
    private static String canonical(String text,String field){return (field.equals("regions")?REGION_EQUIVALENTS:LANGUAGE_EQUIVALENTS).getOrDefault(key(text),key(text));}
    // Only explicit documentary spellings share a filter value; source metadata stays untouched.
    private static String canonicalGenre(String text){return switch(key(text)){case "纪录","纪录片","纪录电影","纪录影片","documentary"->"纪录";default->text;};}
    private static Set<String> canonicalGenres(Collection<String> values){Set<String> out=new HashSet<>();for(String value:values)out.add(canonicalGenre(value));return out;}
    private Dataset dataset(){
        long accessNow = System.nanoTime();
        lastAccessNanos = accessNow == 0L ? 1L : accessNow;
        if(sharedCatalog!=null){
            return sharedCatalog.current().researchView();
        }
        Dataset current = cached;
        long lastRefreshed = refreshed;
        long now = System.currentTimeMillis();
        if (current != null && lastRefreshed > 0L && (now - lastRefreshed) < DATASET_TTL_MS) {
            return current;
        }
        if (current != null && lastRefreshed > 0L && (now - lastRefreshed) < DATASET_MAX_STALE_MS) {
            triggerBackgroundRefresh();
            return current;
        }
        synchronized (datasetLock) {
            current = cached;
            lastRefreshed = refreshed;
            now = System.currentTimeMillis();
            if (current != null && lastRefreshed > 0L && (now - lastRefreshed) < DATASET_TTL_MS) {
                return current;
            }
            return reloadDatasetLocked(current);
        }
    }
    @Scheduled(fixedDelay = 300_000L, initialDelay = 300_000L)
    void evictIdleDataset() {
        long lastAccess = lastAccessNanos;
        if (lastAccess == 0L || cached == null) return;
        if (System.nanoTime() - lastAccess < DATASET_IDLE_TTL_NANOS) return;
        synchronized (datasetLock) {
            long recheckedAccess = lastAccessNanos;
            if (recheckedAccess == 0L || cached == null) return;
            if (System.nanoTime() - recheckedAccess >= DATASET_IDLE_TTL_NANOS) {
                cached = null;
                refreshed = 0L;
            }
        }
    }
    private void triggerBackgroundRefresh() {
        if (!refreshing.compareAndSet(false, true)) return;
        try {
            BackgroundRefreshExecutor.shared().execute(() -> {
                try {
                    synchronized (datasetLock) {
                        Dataset current = cached;
                        if (current != null && (System.currentTimeMillis() - refreshed) < DATASET_TTL_MS) {
                            return;
                        }
                        reloadDatasetLocked(current);
                    }
                } catch (RuntimeException error) {
                    log.warn("CatalogResearchService background refresh skipped: type={}", error.getClass().getSimpleName());
                    refreshed = System.currentTimeMillis() - (DATASET_TTL_MS - DATASET_RETRY_BACKOFF_MS);
                } finally {
                    refreshing.set(false);
                }
            });
        } catch (RuntimeException rejected) {
            refreshing.set(false);
        }
    }
    private Dataset reloadDatasetLocked(Dataset current) {
        String watermark = catalogWatermark();
        if (current != null && watermark != null && watermark.equals(current.watermark)) {
            refreshed = System.currentTimeMillis();
            return current;
        }
        List<ObjectNode> docs=jdbc.query("SELECT m.id,m.title_cn,m.title_en,m.year,m.category,m.tmdb_type,m.season,m.series_name,m.genres,m.directors,m.actors,m.summary,m.aliases,m.regions,m.languages,m.runtime,m.douban_score,m.imdb_score,m.tmdb_vote_average,COALESCE(m.tmdb_popularity,0)+COALESCE(m.popularity,0) heat,COALESCE(rc.cnt,0) resources FROM movie_metadata m LEFT JOIN (SELECT /*+ INDEX(resource_link idx_resource_link_active_movie_cover) */ movie_id, COUNT(*) cnt FROM resource_link WHERE status='ACTIVE' AND audit_status=1 AND deleted_at IS NULL AND link_status='NORMAL' GROUP BY movie_id) rc ON rc.movie_id=m.id WHERE m.status='ACTIVE' AND m.deleted_at IS NULL ORDER BY m.id LIMIT 50000",(rs,n)->{
            ObjectNode d=mapper.createObjectNode();for(String k:List.of("id","title_cn","title_en","category","tmdb_type","series_name","summary","aliases")){
                String value=rs.getString(k);if(value!=null){if("category".equals(k))value=JsonStringListParser.canonicalize(value);d.put(switch(k){case "title_cn"->"titleCn";case "title_en"->"titleEn";case "series_name"->"seriesName";case "tmdb_type"->"tmdbType";default->k;},value);}
            }
            if(rs.getObject("year")!=null)d.put("year",rs.getInt("year"));if(rs.getObject("season")!=null)d.put("season",rs.getInt("season"));
            d.set("genres",JsonStringListParser.parseToArrayNode(rs.getString("genres"),mapper,true));
            d.set("directors",JsonStringListParser.parseToArrayNode(rs.getString("directors"),mapper,false));
            d.set("actors",JsonStringListParser.parseToArrayNode(rs.getString("actors"),mapper,false));
            d.set("regions",JsonStringListParser.parseToArrayNode(rs.getString("regions"),mapper,true));
            d.set("languages",JsonStringListParser.parseToArrayNode(rs.getString("languages"),mapper,true));
            for(String k:List.of("douban_score","imdb_score","tmdb_vote_average"))if(rs.getObject(k)!=null)d.put(switch(k){case "douban_score"->"doubanScore";case "imdb_score"->"imdbScore";default->"tmdbVoteAverage";},rs.getDouble(k));
            Integer runtime=NaturalMovieQuery.runtimeMinutes(rs.getString("runtime"));if(runtime!=null)d.put("runtimeMinutes",runtime);
            d.put("popularity",rs.getDouble("heat")).put("resourceCount",rs.getInt("resources"));
            String embedding=String.join("\n",d.path("titleCn").asText(),d.path("titleEn").asText(),d.path("aliases").asText(),d.path("seriesName").asText(),d.path("genres").toString(),d.path("directors").toString(),d.path("actors").toString(),d.path("summary").asText());
            if(embedding.length()>2200)embedding=embedding.substring(0,2200);
            d.put("embeddingText",embedding).put("fingerprint",fingerprint(embedding));return d;
        });
        for(ObjectNode doc:docs)doc.set("mediaIdentity",CatalogMediaIdentity.describe(doc,mapper));
        if(current!=null&&current.docs.equals(docs)){refreshed=System.currentTimeMillis();return current;}
        List<Film> films=new ArrayList<>(docs.size());Map<String,ObjectNode> byId=new HashMap<>(Math.max(16,(int)(docs.size()/0.75f)+1));for(ObjectNode d:docs){
            films.add(new Film(d.path("id").asText(),d.path("titleCn").asText(),d.path("titleEn").asText(),d.has("year")?d.path("year").asInt():null,d.path("category").asText(),null,d.path("seriesName").asText(),strings(d,"genres"),strings(d,"directors"),strings(d,"actors"),rating(d,"any"),d.path("popularity").asDouble(),d.path("resourceCount").asInt(),d.path("summary").asText(),d.path("aliases").asText(),strings(d,"regions"),strings(d,"languages"),d.has("runtimeMinutes")?d.path("runtimeMinutes").asInt():null));byId.put(d.path("id").asText(),d);
        }
        Dataset next=new Dataset(List.copyOf(docs),List.copyOf(films),Map.copyOf(byId),films.stream().collect(java.util.stream.Collectors.toUnmodifiableMap(Film::id,f->f)),watermark);
        cached=next;refreshed=System.currentTimeMillis();return next;
    }
    private String catalogWatermark() {
        try {
            Map<String, Object> m = jdbc.queryForMap("SELECT /*+ INDEX(movie_metadata idx_movie_status_deleted_updated) */ COUNT(*) c, COALESCE(MAX(updated_at),'1970-01-01') u FROM movie_metadata WHERE status='ACTIVE' AND deleted_at IS NULL");
            Map<String, Object> r = jdbc.queryForMap("SELECT /*+ INDEX(resource_link idx_resource_link_active_movie_cover) */ COUNT(*) c, COALESCE(MAX(updated_at),'1970-01-01') u FROM resource_link WHERE status='ACTIVE' AND audit_status=1 AND deleted_at IS NULL AND link_status='NORMAL'");
            if (m == null || r == null || m.get("c") == null || r.get("c") == null) return null;
            return m.get("c") + ":" + m.get("u") + "|" + r.get("c") + ":" + r.get("u");
        } catch (Exception ignored) {
            return null;
        }
    }
    public static String fingerprint(String text){try{return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
    public ObjectNode documents(int page,int size){Dataset data=dataset();int n=Math.max(1,Math.min(200,size)),start=Math.max(0,page-1)*n;var result=mapper.createObjectNode().put("total",data.docs.size()).put("truncated",data.docs.size()==50000).put("queriedAt",Instant.now().toString());var items=result.putArray("documents");for(int i=start;i<Math.min(start+n,data.docs.size());i++)items.add(data.docs.get(i).deepCopy());return result;}
    private static List<String> strings(JsonNode n,String k){List<String> out=new ArrayList<>();for(JsonNode v:n.path(k))if(v.isTextual())out.add(v.asText());return out;}
    private static boolean names(JsonNode doc,String field,List<String> names){return names.stream().allMatch(w->strings(doc,field).stream().anyMatch(v->key(v).contains(key(w))));}
    private static boolean any(JsonNode doc,String field,List<String> values){return values.isEmpty()||values.stream().anyMatch(w->strings(doc,field).stream().anyMatch(v->canonical(v,field).equals(canonical(w,field))));}
    private static double rating(JsonNode doc,String source){return switch(source){case "douban"->doc.path("doubanScore").asDouble(-1);case "imdb"->doc.path("imdbScore").asDouble(-1);case "tmdb"->doc.path("tmdbVoteAverage").asDouble(-1);default->Math.max(doc.path("doubanScore").asDouble(-1),Math.max(doc.path("imdbScore").asDouble(-1),doc.path("tmdbVoteAverage").asDouble(-1)));};}
    private boolean eligible(ObjectNode d,MovieQueryPlan p,Set<String> previous,Set<String> seeds){
        if(seeds.contains(d.path("id").asText())||p.list("excludedIds").contains(d.path("id").asText()))return false;
        if(p.text("scope").equals("previousResults")&&!previous.contains(d.path("id").asText()))return false;
        if(!p.text("category").isBlank()&&!p.text("category").equals(d.path("category").asText()))return false;
        boolean filmRequired=p.has("filmIdentityRequired")?p.flag("filmIdentityRequired"):p.text("category").equals("mv");
        if(filmRequired&&p.list("titles").isEmpty()&&CatalogMediaIdentity.contradictsMovie(d,mapper))return false;
        if(p.has("yearFrom")&&(!d.has("year")||d.path("year").asInt()<p.integer("yearFrom",1900))||p.has("yearTo")&&(!d.has("year")||d.path("year").asInt()>p.integer("yearTo",2100)))return false;
        if(p.has("minRuntime")&&(!d.has("runtimeMinutes")||d.path("runtimeMinutes").asInt()<p.integer("minRuntime",1))||p.has("maxRuntime")&&(!d.has("runtimeMinutes")||d.path("runtimeMinutes").asInt()>p.integer("maxRuntime",600)))return false;
        double r=rating(d,p.text("ratingSource"));if(p.has("minRating")&&r<p.number("minRating",0)||p.has("maxRating")&&(r<0||r>p.number("maxRating",10)))return false;
        Set<String> genres=canonicalGenres(strings(d,"genres"));if(!genres.containsAll(canonicalGenres(p.list("genresAll")))||!p.list("genresAny").isEmpty()&&Collections.disjoint(genres,canonicalGenres(p.list("genresAny")))||!Collections.disjoint(genres,canonicalGenres(p.list("excludedGenres"))))return false;
        if(!names(d,"actors",p.list("actors"))||!names(d,"directors",p.list("directors")))return false;
        for(String field:List.of("actors","directors"))if(!p.list(field+"Any").isEmpty()&&p.list(field+"Any").stream().noneMatch(w->names(d,field,List.of(w))))return false;
        if(p.list("excludedActors").stream().anyMatch(w->names(d,"actors",List.of(w)))||p.list("excludedDirectors").stream().anyMatch(w->names(d,"directors",List.of(w))))return false;
        if(!any(d,"regions",p.list("regionsAny"))||!any(d,"languages",p.list("languagesAny")))return false;
        if(p.list("excludedLanguages").stream().anyMatch(w->any(d,"languages",List.of(w))))return false;
        return p.list("titles").isEmpty()||p.list("titles").stream().anyMatch(t->titleMatches(d,t));
    }
    private static boolean titleMatches(JsonNode doc,String title){
        String wanted=key(title);
        if(wanted.codePointCount(0,wanted.length())>2)return List.of("titleCn","titleEn","aliases","seriesName").stream().anyMatch(k->key(doc.path(k).asText()).contains(wanted));
        if(List.of("titleCn","titleEn","seriesName").stream().anyMatch(k->key(doc.path(k).asText()).equals(wanted)))return true;
        return Arrays.stream(doc.path("aliases").asText().split("[/|,，;；、\\r\\n]+")).anyMatch(alias->key(alias).equals(wanted));
    }
    private static int distance(String a,String b){int[] row=new int[b.length()+1];for(int i=0;i<row.length;i++)row[i]=i;for(int i=1;i<=a.length();i++){int prev=row[0];row[0]=i;for(int j=1;j<=b.length();j++){int old=row[j];row[j]=Math.min(Math.min(row[j]+1,row[j-1]+1),prev+(a.charAt(i-1)==b.charAt(j-1)?0:1));prev=old;}}return row[b.length()];}
    private MovieQueryPlan resolvePeople(MovieQueryPlan original,Dataset data,List<String> unresolved){
        ObjectNode json=original.json();
        for(String field:List.of("actors","actorsAny","directors","directorsAny","excludedActors","excludedDirectors")){
            List<String> requestedNames=original.list(field);ArrayNode resolved=json.putArray(field);
            if(requestedNames.isEmpty())continue;
            String source=field.toLowerCase(Locale.ROOT).contains("actor")?"actors":"directors";
            Map<String,String> dictionary=data.people(source).exact;
            for(String requested:requestedNames){
                String cleaned=requested.replaceFirst("(?:最近|近期|近[一二三四五六七八九十0-9]+年)$","");String wanted=key(cleaned);
                List<String> exact=dictionary.keySet().stream().filter(n->n.equals(wanted)||wanted.length()>=2&&n.contains(wanted)).toList();
                if(!exact.isEmpty()){resolved.add(cleaned);continue;}
                int best=100;String selected=null;boolean tie=false;
                if(wanted.length()>=4)for(var entry:dictionary.entrySet()){
                    if(Math.abs(entry.getKey().length()-wanted.length())>1)continue;int diff=distance(wanted,entry.getKey());
                    if(diff<best){best=diff;selected=entry.getValue();tie=false;}else if(diff==best)tie=true;
                }
                if(best<=1&&!tie)resolved.add(selected);else{resolved.add(cleaned);unresolved.add((source.equals("actors")?"演员":"导演")+"“"+requested+"”");}
            }
        }
        return MovieQueryPlan.parse(json,mapper);
    }
    /** Recover actual catalog people omitted by a small model; original punctuation bounds polarity. */
    private MovieQueryPlan explicitPeople(MovieQueryPlan input,Dataset data,String message){
        if(message.isBlank())return input;
        String unquoted=message.replaceAll("《[^》]*》","");String literal=key(unquoted);ObjectNode plan=input.json();
        for(String field:List.of("actors","directors")){
            List<Map.Entry<String,String>> ordered=data.people(field).literal;
            List<int[]> occupied=new ArrayList<>();
            for(var entry:ordered){
                String word=entry.getKey();int position=literal.indexOf(word);if(position<0)continue;
                while(position>=0&&numericFragment(literal,word,position))position=literal.indexOf(word,position+word.length());
                if(position<0){clearPerson(plan,word);continue;}
                int end=position+word.length();boolean overlaps=false;for(int[] span:occupied)if(position<span[1]&&end>span[0]){overlaps=true;break;}if(overlaps)continue;
                occupied.add(new int[]{position,end});
                if(nonPerformingReference(unquoted,word)){clearPerson(plan,word);continue;}
                boolean other=data.people(field.equals("actors")?"directors":"actors").exact.containsKey(key(entry.getValue()));
                if(other){boolean directing=literal.matches("(?s).*"+java.util.regex.Pattern.quote(word)+".{0,6}(?:导演|执导|作品).*" );if(directing==field.equals("actors"))continue;}
                boolean exclude=negativePerson(unquoted,word);String target=exclude?(field.equals("actors")?"excludedActors":"excludedDirectors"):(strings(plan,field+"Any").isEmpty()?field:field+"Any");
                // Prefer explicit polarity even if the model reversed it.
                for(String opposite:exclude?List.of(field,field+"Any"):List.of(field.equals("actors")?"excludedActors":"excludedDirectors")){
                    ArrayNode keep=mapper.createArrayNode();for(JsonNode n:plan.path(opposite))if(!key(n.asText()).contains(word)&&!word.contains(key(n.asText())))keep.add(n);if(plan.has(opposite))plan.set(opposite,keep);
                }
                ArrayNode canonicalNames=mapper.createArrayNode();for(JsonNode n:plan.path(target))if(!word.contains(key(n.asText()))&&!key(n.asText()).contains(word))canonicalNames.add(n);
                canonicalNames.add(entry.getValue());plan.set(target,canonicalNames);
            }
        }
        return MovieQueryPlan.parse(plan,mapper);
    }
    private void clearPerson(ObjectNode plan,String word){
        for(String field:List.of("actors","actorsAny","directors","directorsAny","excludedActors","excludedDirectors")){
            ArrayNode keep=mapper.createArrayNode();for(JsonNode n:plan.path(field))if(!key(n.asText()).contains(word)&&!word.contains(key(n.asText())))keep.add(n);
            if(plan.has(field))plan.set(field,keep);
        }
    }
    private static boolean numericFragment(String literal,String word,int position){
        return !word.isEmpty()&&Character.isDigit(word.charAt(0))&&position>0&&Character.isDigit(literal.charAt(position-1));
    }
    private static boolean nonPerformingReference(String message,String word){
        boolean authored=false;
        for(String clause:message.split("[，。；,;!?！？]")){
            String text=key(clause);
            for(int at=text.indexOf(word);at>=0;at=text.indexOf(word,at+word.length())){
                String before=text.substring(Math.max(0,at-10),at),after=text.substring(at+word.length(),Math.min(text.length(),at+word.length()+12));
                // Scan every mention: an author may be requested as an actor/director later in the same clause.
                boolean deniedRole=before.matches(".*(?:不是|并非|不当|不作为)(?:演员|主演|参演|出演|饰演|导演|执导)(?:为|是|由)?$");
                if(!deniedRole&&(before.matches(".*(?:演员|主演|参演|出演|饰演|导演|执导)(?:为|是|由)?$")||after.matches("^(?:[的所]{0,2})?(?:主演|参演|出演|饰演|导演|执导).*")))return false;
                if(before.matches(".*(?:原作者|作者|作家|编剧|原著|原作)(?:是|为|由)?$")||after.matches("^.{0,6}(?:原著|原作|小说|著作|作品改编|创作|编剧).*"))authored=true;
            }
        }
        return authored;
    }
    private static boolean negativePerson(String message,String word){
        for(String clause:message.split("[，。；,;!?！？]|(?:但是|而是|不过)")){
            String normalized=key(clause);int at=normalized.indexOf(word);if(at>=0)return normalized.substring(Math.max(0,at-10),at).matches(".*(?:不要|排除|不看|不是|别放|不含|不包括|除去|不喜欢|非).*");
        }
        return false;
    }
    private MovieQueryPlan explicitCategory(MovieQueryPlan initial,JsonNode request,JsonNode context,String message){
        if(message.isBlank()||initial.text("intent").equals("details")||initial.text("intent").equals("clarify"))return initial;
        ObjectNode plan=initial.json();String literal=NaturalMovieQuery.explicitCategory(message);
        if(literal!=null)plan.put("category",literal);
        else if(request.path("inheritContext").asBoolean()&&context.path("queryPlan").has("category"))
            plan.set("category",context.path("queryPlan").path("category").deepCopy());
        else plan.remove("category");
        Boolean identity=NaturalMovieQuery.explicitFilmIdentityRequired(message);
        if(identity!=null)plan.put("filmIdentityRequired",identity);
        else if(request.path("inheritContext").asBoolean()&&context.path("queryPlan").isObject()){
            JsonNode trusted=context.path("queryPlan");
            plan.put("filmIdentityRequired",trusted.has("filmIdentityRequired")?trusted.path("filmIdentityRequired").asBoolean():trusted.path("category").asText().equals("mv"));
        }else plan.put("filmIdentityRequired",false);
        return MovieQueryPlan.parse(plan,mapper);
    }
    public ObjectNode query(JsonNode body,JsonNode context){
        MovieQueryPlan initial=MovieQueryPlan.parse(body.path("plan"),mapper).inherit(context,mapper);Dataset data=dataset();List<String> unresolved=new ArrayList<>();String message=body.path("message").asText("");if(message.length()>1200||message.chars().anyMatch(c->c<32&&c!=10&&c!=13))throw new IllegalArgumentException("查询原文格式无效");MovieQueryPlan p=resolvePeople(explicitPeople(explicitCategory(initial,body.path("plan"),context,message),data,message),data,unresolved);
        ObjectNode result=mapper.createObjectNode().put("source","GYing catalog").put("queriedAt",Instant.now().toString());result.set("queryPlan",p.json());
        Set<String> previous=new LinkedHashSet<>(strings(context,"candidateIds"));
        if(p.text("scope").equals("previousResults")&&previous.stream().noneMatch(data.byId::containsKey)){
            return clarify(result,p,"上一轮没有可用的影片候选，暂不能在那份列表中筛选或排序。请先补充查找条件，或明确要重新查片库。");
        }
        if(!unresolved.isEmpty()){
            result.put("answer","片库暂不能确定人物身份："+String.join("、",unresolved)+"。请核对姓名，或查看联网补充。");result.putArray("movies");result.set("unresolvedPeople",mapper.valueToTree(unresolved));return result.put("total",0);
        }
        if(p.text("intent").equals("clarify")){result.put("answer",p.text("clarification").isBlank()?"请补充片名、人物或你最在意的条件。":p.text("clarification"));result.putArray("movies");return result.put("total",0);}
        if(p.text("intent").equals("details")){
            String id=p.text("movieId");
            if(!id.isBlank()&&leasedHistoricalDetails(body,context,message)&&!liveFirstCandidate(context,id))
                return clarify(result,p,"更早列表的影片上下文已过期或无法完整核对，请重新提供片名及版本信息，再查询本次详情。");
            int ordinal=p.integer("ordinal",0);if(id.isBlank()&&ordinal>0&&ordinal<=previous.size())id=new ArrayList<>(previous).get(ordinal-1);
            if(id.isBlank()&&!p.list("titles").isEmpty()){
                List<ObjectNode> exact=data.docs.stream().filter(d->p.list("titles").stream().anyMatch(t->key(t).equals(key(d.path("titleCn").asText()))||key(t).equals(key(d.path("titleEn").asText())))).filter(d->eligible(d,p,previous,Set.of())).toList();
                if(exact.size()==1)id=exact.get(0).path("id").asText();
            }
            if(!data.byId.containsKey(id))return clarify(result,p,"无法确定你指的是哪一部，请选择前一轮影片，或补充片名、年份及导演等版本信息。");
            return result.put("selectedId",id).put("total",1).put("answer","已定位片库影片，继续查询本次详情。");
        }
        Set<String> seeds=new HashSet<>();if(!p.text("seedTitle").isBlank())for(ObjectNode d:data.docs)if(key(d.path("titleCn").asText()).equals(key(p.text("seedTitle")))||key(d.path("titleEn").asText()).equals(key(p.text("seedTitle"))))seeds.add(d.path("id").asText());
        Predicate<Film> filter=f->eligible(data.byId.get(f.id()),p,previous,p.text("intent").equals("similar")?seeds:Set.of());
        String topic=p.text("semanticText");boolean themed=p.list("titles").isEmpty()&&!topic.isBlank()||p.text("intent").equals("similar");
        Map<String,Double> ranks=new HashMap<>();Map<String,List<String>> reasons=new HashMap<>();
        List<CatalogTextIndex.Hit> lexical=topic.isBlank()?List.of():data.lexical().recall(topic,filter,100);int rank=0;
        for(var hit:lexical){ranks.merge(hit.movie().id(),1D/(60+ ++rank),Double::sum);reasons.put(hit.movie().id(),new ArrayList<>(hit.reasons()));}
        JsonNode dense=body.path("denseCandidates");if(!dense.isMissingNode()&&(!dense.isArray()||dense.size()>100))throw new IllegalArgumentException("语义候选数量无效");
        int stale=0;rank=0;Set<String> seen=new HashSet<>();for(JsonNode hit:dense){
            String id=hit.path("id").asText();double score=hit.path("score").asDouble(-2);ObjectNode doc=data.byId.get(id);
            if(!hit.isObject()||!hit.path("score").isNumber()||!hit.path("id").isTextual()||!hit.path("fingerprint").isTextual()||!Double.isFinite(score)||score< -1||score>1||!hit.path("fingerprint").asText().matches("[a-f0-9]{64}")||!id.matches("[A-Za-z0-9_-]{1,64}"))throw new IllegalArgumentException("无效的语义候选");
            if(doc==null||!doc.path("fingerprint").asText().equals(hit.path("fingerprint").asText())){stale++;continue;}
            if(!seen.add(id)||!eligible(doc,p,previous,p.text("intent").equals("similar")?seeds:Set.of()))continue;
            if(score<.40)continue;ranks.merge(id,1D/(60+ ++rank),Double::sum);reasons.computeIfAbsent(id,k->new ArrayList<>()).add("简介语义候选（需结合资料核对）");
        }
        if(p.text("intent").equals("similar")&&!seeds.isEmpty()){
            List<Film> nearby=data.films.stream().filter(filter).sorted(Comparator.comparingDouble((Film f)->seeds.stream().map(data.filmById::get).mapToDouble(seed->similarity(seed,f)).max().orElse(0)).reversed()).limit(100).toList();rank=0;
            for(Film f:nearby){ranks.merge(f.id(),.35/(60+ ++rank),Double::sum);reasons.computeIfAbsent(f.id(),k->new ArrayList<>()).add("参照片内容特征候选");}
        }
        List<ObjectNode> matches=new ArrayList<>();for(Film f:data.films)if(filter.test(f)&&(!themed||ranks.containsKey(f.id())))matches.add(data.byId.get(f.id()));
        String sort=p.text("sort");Comparator<ObjectNode> order=switch(sort){case "rating_desc"->Comparator.comparingDouble((ObjectNode d)->rating(d,p.text("ratingSource"))).reversed();case "year_asc"->Comparator.comparingInt(d->d.path("year").asInt(9999));case "year_desc"->Comparator.comparingInt((ObjectNode d)->d.path("year").asInt()).reversed();case "popularity_desc"->Comparator.comparingDouble((ObjectNode d)->d.path("popularity").asDouble()).reversed();default->Comparator.comparingDouble((ObjectNode d)->ranks.getOrDefault(d.path("id").asText(),0D)).reversed().thenComparing(Comparator.comparingDouble((ObjectNode d)->rating(d,"any")).reversed());};
        matches.sort(order.thenComparing(d->d.path("id").asText()));
        int limit=p.integer("limit",10);if(body.has("candidateLimit")){if(!body.path("candidateLimit").isIntegralNumber()||body.path("candidateLimit").asInt()<1||body.path("candidateLimit").asInt()>20)throw new IllegalArgumentException("候选数量无效");limit=body.path("candidateLimit").asInt();}var movies=result.putArray("movies");for(ObjectNode doc:matches.subList(0,Math.min(limit,matches.size()))){
            ObjectNode item=doc.deepCopy();item.remove(List.of("embeddingText","fingerprint","popularity"));if(item.path("summary").asText().length()>700)item.put("summary",item.path("summary").asText().substring(0,700));
            double score=rating(doc,p.text("ratingSource"));if(score<0)item.putNull("rating");else item.put("rating",score);
            item.put("ratingSource",p.text("ratingSource").isBlank()?"any":p.text("ratingSource"));var why=item.putArray("reasons");for(String reason:reasons.getOrDefault(doc.path("id").asText(),List.of("符合本次可核验的片库筛选条件")))why.add(reason);movies.add(item);
        }
        result.put("total",matches.size()).put("returned",movies.size()).put("truncated",matches.size()>movies.size()).put("semanticStaleCandidates",stale).put("retrieval",dense.isEmpty()?"lexical":"hybrid-rrf");
        result.set("unverifiedConditions",mapper.valueToTree(p.list("unsupportedConditions")));
        String answer=movies.isEmpty()?"本次片库检索没有找到可确认的候选。":themed?"找到以下可能符合描述的候选，简介和匹配依据列在下方。":"按本次已识别条件找到 "+matches.size()+" 部，先展示 "+movies.size()+" 部。";
        if(!p.list("unsupportedConditions").isEmpty())answer+=" 片库不能完整核验这些要求："+String.join("、",p.list("unsupportedConditions"))+"；不能保证下列候选满足它们。";
        return result.put("answer",answer);
    }
    private static boolean leasedHistoricalDetails(JsonNode body,JsonNode context,String message) {
        // The controller has already resolved this context through the current job/lease.
        return body.path("jobId").asText().matches("[a-f0-9-]{36}")&&body.path("lease").asText().matches("[a-f0-9-]{36}")
            &&(context.has("historyComplete")||context.has("candidateHistory")||context.has("expiresAt"))
            &&message.replaceAll("《[^》]*》"," ").matches("(?s).*(?:最开始|第一轮|最早那份|第一份(?:列表|名单|结果)).*");
    }
    private static boolean liveFirstCandidate(JsonNode context,String id) {
        if(!context.path("historyComplete").asBoolean()||!liveCandidateRound(context))return false;
        JsonNode history=context.path("candidateHistory");
        if(!history.isArray()||history.size()>3)return false;
        for(JsonNode round:history)if(!liveCandidateRound(round))return false;
        JsonNode first=history.isEmpty()?context:history.get(0);
        return strings(first,"candidateIds").contains(id);
    }
    private static boolean liveCandidateRound(JsonNode round) {
        try { return round.isObject()&&Instant.now().isBefore(Instant.parse(round.path("expiresAt").asText())); }
        catch(RuntimeException e) { return false; }
    }
    private ObjectNode clarify(ObjectNode result,MovieQueryPlan plan,String message){
        ObjectNode value=plan.json();value.put("intent","clarify").put("clarification",message).put("inheritContext",false);
        value.remove(List.of("ordinal","movieId","replaceRanges"));
        result.set("queryPlan",value);result.put("answer",message).put("total",0).putArray("movies");return result;
    }
}
