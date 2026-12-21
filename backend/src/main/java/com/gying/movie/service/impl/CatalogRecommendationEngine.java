package com.gying.movie.service.impl;

import java.util.*;

/** Content features are computed once per catalog; user identities never enter feature vectors. */
public final class CatalogRecommendationEngine {
    private CatalogRecommendationEngine() { }
    public static final String VERSION = "content-features-v2";
    private static final String[] EMPTY_STRINGS = new String[0];
    private static final double LOG_1001 = Math.log(1001);
    private static final double SCALE_GENRE = Math.sqrt(.50);
    private static final double SCALE_DIRECTOR = Math.sqrt(.15);
    private static final double SCALE_ACTOR = Math.sqrt(.10);
    private static final double SCALE_CATEGORY = Math.sqrt(.10);
    private static final double SCALE_DECADE = Math.sqrt(.05);
    private static final double SCALE_REGION = Math.sqrt(.05);
    private static final double SCALE_LANGUAGE = Math.sqrt(.05);

    public record Film(String id, String titleCn, String titleEn, Integer year, String category,
                       String posterUrl, String seriesName, List<String> genres, List<String> directors,
                       List<String> actors, double rating, double popularity, int resources,
                       String summary, String aliases, List<String> regions, List<String> languages, Integer runtimeMinutes) {
        public Film(String id, String titleCn, String titleEn, Integer year, String category,
                    String posterUrl, String seriesName, List<String> genres, List<String> directors,
                    List<String> actors, double rating, double popularity, int resources) {
            this(id,titleCn,titleEn,year,category,posterUrl,seriesName,genres,directors,actors,rating,popularity,resources,
                    "","",List.of(),List.of(),null);
        }
        public String title() { return titleCn == null || titleCn.isBlank() ? Objects.toString(titleEn, id) : titleCn; }
    }
    public record Interaction(String user, String movie) { }
    public record Ranked(Film movie, double score, List<String> reasons, Map<String, Double> signals) { }
    public record Constraints(Set<String> genres, String category, Integer year, double minRating,
                              Integer yearFrom, Integer yearTo, Integer maxRuntime, Set<String> excludedGenres,
                              Set<String> directors, Set<String> actors, Set<String> regions, Set<String> languages) {
        public Constraints {
            genres=copy(genres); excludedGenres=copy(excludedGenres); directors=copy(directors);
            actors=copy(actors); regions=copy(regions); languages=copy(languages);
        }
        public Constraints(Set<String> genres,String category,Integer year,double minRating) {
            this(genres,category,year,minRating,null,null,null,Set.of(),Set.of(),Set.of(),Set.of(),Set.of());
        }
        private static Set<String> copy(Set<String> items) { return items==null?Set.of():Set.copyOf(items); }
        public static Constraints none() { return new Constraints(Set.of(),null,null,0); }
        public boolean matches(Film f) {
            return (category==null||category.equals(f.category())) && (year==null||year.equals(f.year()))
                    && (yearFrom==null||f.year()!=null&&f.year()>=yearFrom)
                    && (yearTo==null||f.year()!=null&&f.year()<=yearTo) && f.rating()>=minRating
                    && (maxRuntime==null||f.runtimeMinutes()!=null&&f.runtimeMinutes()<=maxRuntime)
                    && set(f.genres()).containsAll(genres) && Collections.disjoint(set(f.genres()),excludedGenres)
                    && contains(f.directors(),directors) && contains(f.actors(),actors)
                    && contains(f.regions(),regions) && contains(f.languages(),languages);
        }
        private static String nameKey(String value) {
            return java.text.Normalizer.normalize(value,java.text.Normalizer.Form.NFKC)
                    .toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\s]", "");
        }
        private static boolean contains(List<String> values,Set<String> wanted) {
            return wanted.stream().allMatch(w->values!=null&&values.stream().anyMatch(v->nameKey(v).contains(nameKey(w))));
        }
    }

    static final class FilmSets {
        final String[] genres;
        final String[] directors;
        final String[] actors;
        final String[] languages;
        final String[] regions;
        final double actorWeight;
        final double directorWeight;
        final double languageWeight;
        final double regionWeight;
        final boolean hasDecade;
        final int decade;
        final double quality;
        final double heat;

        private FilmSets(String[] genres, String[] directors, String[] actors,
                         String[] languages, String[] regions,
                         boolean hasDecade, int decade, double quality, double heat) {
            this.genres = genres;
            this.directors = directors;
            this.actors = actors;
            this.languages = languages;
            this.regions = regions;
            this.actorWeight = actors.length == 0 ? 0D : SCALE_ACTOR / Math.sqrt(actors.length);
            this.directorWeight = directors.length == 0 ? 0D : SCALE_DIRECTOR / Math.sqrt(directors.length);
            this.languageWeight = languages.length == 0 ? 0D : SCALE_LANGUAGE / Math.sqrt(languages.length);
            this.regionWeight = regions.length == 0 ? 0D : SCALE_REGION / Math.sqrt(regions.length);
            this.hasDecade = hasDecade;
            this.decade = decade;
            this.quality = quality;
            this.heat = heat;
        }

        static FilmSets of(Film film) {
            Integer year = film.year();
            return new FilmSets(
                    uniqueSorted(film.genres()),
                    uniqueSorted(film.directors()),
                    uniqueSorted(film.actors()),
                    uniqueSorted(film.languages()),
                    uniqueSorted(film.regions()),
                    year != null,
                    year == null ? 0 : year / 10,
                    Math.max(0, Math.min(1, film.rating() / 10)),
                    Math.min(1, Math.log1p(Math.max(0, film.popularity())) / LOG_1001));
        }
    }

    private record FeatureVector(int[] keyIds, double[] values) { }

    private record Scored(Film movie, FeatureVector vector, FilmSets sets, double score,
                          double content, double collab, double quality, double heat) { }

    private static String[] uniqueSorted(List<String> items) {
        if (items == null || items.isEmpty()) return EMPTY_STRINGS;
        int size = items.size();
        if (size == 1) {
            String single = items.get(0);
            return single == null ? EMPTY_STRINGS : new String[] { single };
        }
        String[] copy = new String[size];
        int count = 0;
        for (int index = 0; index < size; index++) {
            String item = items.get(index);
            if (item != null) copy[count++] = item;
        }
        if (count == 0) return EMPTY_STRINGS;
        Arrays.sort(copy, 0, count);
        int unique = 1;
        for (int index = 1; index < count; index++) {
            if (!copy[index].equals(copy[unique - 1])) {
                copy[unique++] = copy[index];
            }
        }
        return unique == copy.length ? copy : Arrays.copyOf(copy, unique);
    }

    private static int intersectionCountSorted(String[] left, String[] right) {
        if (left.length == 0 || right.length == 0) return 0;
        int leftIndex = 0;
        int rightIndex = 0;
        int intersection = 0;
        while (leftIndex < left.length && rightIndex < right.length) {
            int cmp = left[leftIndex].compareTo(right[rightIndex]);
            if (cmp == 0) {
                intersection++;
                leftIndex++;
                rightIndex++;
            } else if (cmp < 0) {
                leftIndex++;
            } else {
                rightIndex++;
            }
        }
        return intersection;
    }

    private static double jaccardSorted(String[] left, String[] right) {
        if (left.length == 0 || right.length == 0) return 0D;
        int intersection = intersectionCountSorted(left, right);
        if (intersection == 0) return 0D;
        return (double) intersection / (left.length + right.length - intersection);
    }

    static double similarity(FilmSets left, String leftCategory, FilmSets right, String rightCategory) {
        return .65 * jaccardSorted(left.genres, right.genres)
                + .15 * jaccardSorted(left.directors, right.directors)
                + .10 * jaccardSorted(left.actors, right.actors)
                + .10 * (Objects.equals(leftCategory, rightCategory) ? 1 : 0);
    }

    private static Set<String> set(List<String> items) { return items == null ? new TreeSet<>() : new TreeSet<>(items); }
    public static double similarity(Film left, Film right) {
        return similarity(FilmSets.of(left), left.category(), FilmSets.of(right), right.category());
    }
    private static final Map<String,Double> FIELD_WEIGHTS=Map.of("genre",.50,"director",.15,"actor",.10,"category",.10,"decade",.05,"region",.05,"language",.05);
    public record UserFeatures(Map<String,Double> vector,Map<String,Double> seeds,Map<String,Film> sources) {
        public UserFeatures {
            vector = Collections.unmodifiableMap(new TreeMap<>(vector));
            seeds = Collections.unmodifiableMap(new TreeMap<>(seeds));
            sources = Collections.unmodifiableMap(new TreeMap<>(sources));
        }
        public boolean personalized() { return !seeds.isEmpty(); }
    }
    public static final class FeatureIndex {
        private final List<Film> films;
        private final Map<String,Film> byId;
        private final String[] vocab;
        private final Map<String,FeatureVector> vectors;
        public FeatureIndex(List<Film> catalog) {
            films = List.copyOf(catalog);
            int filmCount = films.size();
            Map<String, Film> ids = new HashMap<>(Math.max(16, (int) (filmCount / 0.75f) + 1));
            Map<String, Double> df = new HashMap<>();
            Set<String> keySet = new HashSet<>();
            for (Film film : films) {
                ids.put(film.id(), film);
                for (String genre : uniqueSorted(film.genres())) {
                    df.merge(genre, 1D, Double::sum);
                    keySet.add("genre:" + genre);
                }
                for (String director : uniqueSorted(film.directors())) {
                    keySet.add("director:" + director);
                }
                for (String actor : uniqueSorted(film.actors())) {
                    keySet.add("actor:" + actor);
                }
                for (String region : uniqueSorted(film.regions())) {
                    keySet.add("region:" + region);
                }
                for (String language : uniqueSorted(film.languages())) {
                    keySet.add("language:" + language);
                }
                if (film.category() != null) {
                    keySet.add("category:" + film.category());
                }
                if (film.year() != null) {
                    keySet.add("decade:" + (film.year() / 10));
                }
            }
            byId = Collections.unmodifiableMap(ids);
            vocab = keySet.toArray(new String[0]);
            Arrays.sort(vocab);
            Map<String, Integer> keyToId = new HashMap<>(Math.max(16, (int) (vocab.length / 0.75f) + 1));
            for (int id = 0; id < vocab.length; id++) {
                keyToId.put(vocab[id], id);
            }
            Map<String, FeatureVector> built = new HashMap<>(Math.max(16, (int) (filmCount / 0.75f) + 1));
            TreeMap<String, Double> sortedVector = new TreeMap<>();
            for (Film film : films) {
                sortedVector.clear();
                field(sortedVector, "genre", film.genres(), df, filmCount);
                field(sortedVector, "director", film.directors(), Map.of(), 0);
                field(sortedVector, "actor", film.actors(), Map.of(), 0);
                field(sortedVector, "region", film.regions(), Map.of(), 0);
                field(sortedVector, "language", film.languages(), Map.of(), 0);
                if (film.category() != null) {
                    field(sortedVector, "category", List.of(film.category()), Map.of(), 0);
                }
                if (film.year() != null) {
                    field(sortedVector, "decade", List.of(Integer.toString(film.year() / 10)), Map.of(), 0);
                }
                int[] keyIds = new int[sortedVector.size()];
                double[] values = new double[sortedVector.size()];
                int pos = 0;
                for (Map.Entry<String, Double> entry : sortedVector.entrySet()) {
                    keyIds[pos] = keyToId.get(entry.getKey());
                    values[pos] = entry.getValue();
                    pos++;
                }
                built.put(film.id(), new FeatureVector(keyIds, values));
            }
            vectors = Collections.unmodifiableMap(built);
        }
        private static void field(Map<String,Double> target,String name,List<String> values,Map<String,Double> df,int n) {
            String[] sortedValues = uniqueSorted(values);
            if (sortedValues.length == 0) return;
            double scale = Math.sqrt(FIELD_WEIGHTS.get(name));
            if (df.isEmpty()) {
                double weight = scale / Math.sqrt(sortedValues.length);
                for (String value : sortedValues) {
                    target.put(name + ":" + value, weight);
                }
                return;
            }
            double[] weights = new double[sortedValues.length];
            double norm = 0;
            for (int index = 0; index < sortedValues.length; index++) {
                double weight = Math.log((n + 1D) / (df.getOrDefault(sortedValues[index], 0D) + 1)) + 1;
                weights[index] = weight;
                norm += weight * weight;
            }
            if (norm == 0) return;
            double denominator = Math.sqrt(norm);
            for (int index = 0; index < sortedValues.length; index++) {
                target.put(name + ":" + sortedValues[index], scale * weights[index] / denominator);
            }
        }
        public UserFeatures features(Map<String,Double> profile) {
            Map<String, Double> seeds = new TreeMap<>();
            profile.forEach((id, weight) -> {
                if (byId.containsKey(id) && weight != null && Double.isFinite(weight) && weight > 0) {
                    seeds.put(id, weight);
                }
            });
            double total = 0;
            for (double weight : seeds.values()) total += weight;
            Map<String, Double> vector = new TreeMap<>();
            Map<String, Double> support = new HashMap<>();
            Map<String, Film> sources = new TreeMap<>();
            for (Map.Entry<String, Double> seedEntry : seeds.entrySet()) {
                String id = seedEntry.getKey();
                double weight = seedEntry.getValue();
                FeatureVector fv = vectors.get(id);
                Film sourceFilm = byId.get(id);
                for (int index = 0; index < fv.keyIds.length; index++) {
                    String key = vocab[fv.keyIds[index]];
                    double val = fv.values[index];
                    vector.merge(key, weight * val / total, Double::sum);
                    double contribution = weight * val;
                    if (contribution > support.getOrDefault(key, 0D)) {
                        support.put(key, contribution);
                        sources.put(key, sourceFilm);
                    }
                }
            }
            return new UserFeatures(vector, seeds, sources);
        }
        public List<Ranked> recommend(UserFeatures user,Set<String> excluded,List<Interaction> interactions,Constraints constraints,int limit) {
            Map<String, Double> collaborative = collaborative(user.seeds(), interactions);
            Map<String, Double> userVector = user.vector();
            boolean personalized = user.personalized();
            double[] userWeights = null;
            if (!userVector.isEmpty() && vocab.length > 0) {
                userWeights = new double[vocab.length];
                boolean anyMatched = false;
                for (Map.Entry<String, Double> entry : userVector.entrySet()) {
                    Double weight = entry.getValue();
                    if (weight == null) continue;
                    int keyId = Arrays.binarySearch(vocab, entry.getKey());
                    if (keyId >= 0) {
                        userWeights[keyId] = weight;
                        anyMatched = true;
                    }
                }
                if (!anyMatched) {
                    userWeights = null;
                }
            }
            List<Scored> scored = new ArrayList<>();
            for (Film film : films) {
                if (excluded.contains(film.id()) || !constraints.matches(film)) continue;
                FeatureVector fv = vectors.get(film.id());
                double content = 0;
                if (userWeights != null) {
                    int[] keyIds = fv.keyIds;
                    double[] values = fv.values;
                    for (int index = 0; index < keyIds.length; index++) {
                        double userWeight = userWeights[keyIds[index]];
                        if (userWeight != 0D) {
                            content += values[index] * userWeight;
                        }
                    }
                }
                double collab = collaborative.isEmpty() ? 0D : collaborative.getOrDefault(film.id(), 0D);
                double quality = Math.max(0, Math.min(1, film.rating() / 10));
                double heat = Math.min(1, Math.log1p(Math.max(0, film.popularity())) / LOG_1001);
                double score = personalized
                        ? .55 * content + .20 * collab + .15 * quality + .10 * heat
                        : .75 * quality + .25 * heat;
                scored.add(new Scored(film, fv, null, score, content, collab, quality, heat));
            }
            scored.sort(Comparator.comparingDouble(Scored::score).reversed().thenComparing(item -> item.movie().id()));
            List<Scored> selected = diversifyScored(scored, Math.max(1, Math.min(30, limit)));
            String genrePreference = constraints.genres().isEmpty()
                    ? null
                    : "符合本次" + String.join("、", constraints.genres().stream().sorted().toList()) + "偏好";
            List<Ranked> ranked = new ArrayList<>(selected.size());
            for (Scored item : selected) {
                ranked.add(buildRanked(item, user, genrePreference));
            }
            return List.copyOf(ranked);
        }

        private Ranked buildRanked(Scored item, UserFeatures user, String genrePreference) {
            Film film = item.movie();
            FeatureVector fv = item.vector();
            List<String> reasons = new ArrayList<>(4);
            String bestKey = null;
            double bestWeight = Double.NEGATIVE_INFINITY;
            if (!user.sources().isEmpty()) {
                for (int index = 0; index < fv.keyIds.length; index++) {
                    String key = vocab[fv.keyIds[index]];
                    if (!(key.startsWith("genre:") || key.startsWith("director:") || key.startsWith("actor:"))) continue;
                    if (!user.sources().containsKey(key)) continue;
                    double product = fv.values[index] * user.vector().getOrDefault(key, 0D);
                    if (product > bestWeight) {
                        bestWeight = product;
                        bestKey = key;
                    }
                }
            }
            if (bestKey != null) {
                Film source = user.sources().get(bestKey);
                String label = bestKey.substring(bestKey.indexOf(':') + 1);
                reasons.add("与你关注的《" + source.title() + "》"
                        + (bestKey.startsWith("genre:") ? "同属" + label
                        : bestKey.startsWith("director:") ? "有相同导演：" + label : "有相同演员：" + label));
            }
            if (item.collab() > 0) reasons.add("多位收藏相似影片的用户也收藏了这部");
            if (genrePreference != null) reasons.add(genrePreference);
            if (reasons.isEmpty()) {
                reasons.add(user.personalized()
                        ? "结合你的收藏与近期浏览特征推荐"
                        : "根据片库评分与热度推荐；积累收藏后可获得个性化结果");
            }
            if (film.rating() > 0) reasons.add("片库评分 " + String.format(Locale.ROOT, "%.1f", film.rating()));
            return new Ranked(film, item.score(), List.copyOf(reasons),
                    Map.of("content", item.content(), "collaborative", item.collab(),
                            "quality", item.quality(), "popularity", item.heat()));
        }
    }

    /** Aggregate only the neighbors of user's seed items; duplicate user/item pairs add no support. */
    private static Map<String,Double> collaborative(Map<String,Double> seeds,List<Interaction> interactions) {
        if (seeds == null || seeds.isEmpty() || interactions == null || interactions.isEmpty()) {
            return Map.of();
        }
        Map<String,Set<String>> usersByMovie=new HashMap<>(),moviesByUser=new HashMap<>();
        for(Interaction i:interactions) {usersByMovie.computeIfAbsent(i.movie(),k->new HashSet<>()).add(i.user());moviesByUser.computeIfAbsent(i.user(),k->new HashSet<>()).add(i.movie());}
        Map<String,Double> result=new HashMap<>();
        double total=0;
        for(double w:seeds.values()) total+=w;
        double totalWeight=total;
        Map<String,Double> orderedSeeds = seeds instanceof SortedMap ? seeds : new TreeMap<>(seeds);
        orderedSeeds.forEach((seed,weight)-> {
            Set<String> users=usersByMovie.getOrDefault(seed,Set.of());
            if (users.isEmpty()) return;
            Map<String,Integer> support=new TreeMap<>();
            for(String u:users)for(String item:moviesByUser.getOrDefault(u,Set.of()))support.merge(item,1,Integer::sum);
            support.forEach((item,n)->{if(n>=2)result.merge(item,weight/totalWeight*n/Math.sqrt((double)users.size()*usersByMovie.get(item).size()),Double::sum);});
        });
        return result;
    }

    public static List<Ranked> recommend(List<Film> catalog,Map<String,Double> profile,Set<String> excluded,List<Interaction> interactions,Constraints constraints,int limit) {
        FeatureIndex index=new FeatureIndex(catalog);return index.recommend(index.features(profile),excluded,interactions,constraints,limit);
    }

    /**
     * Mathematically equivalent fast path for single-seed related-movie recommendations.
     * Avoids constructing a per-request FeatureIndex, string keys, reasons, or signals.
     */
    static List<Film> recommendRelated(Film seed, List<Film> categoryFilms, FilmSets[] categorySets, int limit) {
        int safeLimit = Math.max(1, Math.min(30, limit));
        FilmSets seedSets = FilmSets.of(seed);
        String seedCategory = seed.category();
        String seedSeries = seed.seriesName();
        boolean hasSeedSeries = seedSeries != null && !seedSeries.isBlank();

        List<Film> filteredFilms = new ArrayList<>();
        List<FilmSets> filteredSets = new ArrayList<>();
        Map<String, int[]> genreDf = new HashMap<>(64);
        for (int index = 0; index < categoryFilms.size(); index++) {
            Film candidate = categoryFilms.get(index);
            if (candidate.id().equals(seed.id()) || !Objects.equals(candidate.category(), seedCategory)) continue;
            FilmSets candidateSets = categorySets != null ? categorySets[index] : FilmSets.of(candidate);
            if (similarity(seedSets, seedCategory, candidateSets, candidate.category()) > .10
                    || (hasSeedSeries && seedSeries.equals(candidate.seriesName()))) {
                filteredFilms.add(candidate);
                filteredSets.add(candidateSets);
                for (String genre : candidateSets.genres) {
                    int[] counter = genreDf.get(genre);
                    if (counter == null) {
                        genreDf.put(genre, new int[] { 1 });
                    } else {
                        counter[0]++;
                    }
                }
            }
        }
        if (filteredFilms.isEmpty()) return List.of();
        for (String genre : seedSets.genres) {
            int[] counter = genreDf.get(genre);
            if (counter == null) {
                genreDf.put(genre, new int[] { 1 });
            } else {
                counter[0]++;
            }
        }
        int n = filteredFilms.size() + 1;
        Map<String, Double> genreIdf = new HashMap<>(Math.max(16, (int) (genreDf.size() / 0.75f) + 1));
        for (Map.Entry<String, int[]> entry : genreDf.entrySet()) {
            genreIdf.put(entry.getKey(), Math.log((n + 1D) / (entry.getValue()[0] + 1D)) + 1);
        }

        double seedGenreNorm = 0;
        double[] seedGenreRaw = new double[seedSets.genres.length];
        for (int index = 0; index < seedSets.genres.length; index++) {
            double weight = genreIdf.getOrDefault(seedSets.genres[index], 1D);
            seedGenreRaw[index] = weight;
            seedGenreNorm += weight * weight;
        }
        double[] seedGenreVec = new double[seedSets.genres.length];
        if (seedGenreNorm > 0) {
            double seedGenreDenom = Math.sqrt(seedGenreNorm);
            for (int index = 0; index < seedSets.genres.length; index++) {
                seedGenreVec[index] = SCALE_GENRE * seedGenreRaw[index] / seedGenreDenom;
            }
        }
        double seedActorVal = seedSets.actorWeight;
        double seedDirectorVal = seedSets.directorWeight;
        String[] seedLanguages = seedSets.languages;
        double seedLanguageVal = seedSets.languageWeight;
        String[] seedRegions = seedSets.regions;
        double seedRegionVal = seedSets.regionWeight;
        double categoryContrib = seedCategory == null ? 0D : SCALE_CATEGORY * SCALE_CATEGORY;
        boolean seedHasDecade = seedSets.hasDecade;
        int seedDecade = seedSets.decade;
        double decadeContrib = SCALE_DECADE * SCALE_DECADE;

        List<Scored> scored = new ArrayList<>(filteredFilms.size());
        for (int index = 0; index < filteredFilms.size(); index++) {
            Film candidate = filteredFilms.get(index);
            FilmSets candidateSets = filteredSets.get(index);
            // Accumulate in exact lexicographical key prefix order: actor, category, decade, director, genre, language, region.
            double content = 0;
            if (seedActorVal > 0 && candidateSets.actorWeight > 0) {
                int matches = intersectionCountSorted(candidateSets.actors, seedSets.actors);
                if (matches > 0) {
                    double pair = candidateSets.actorWeight * seedActorVal;
                    for (int count = 0; count < matches; count++) content += pair;
                }
            }
            if (categoryContrib > 0 && Objects.equals(seedCategory, candidate.category())) {
                content += categoryContrib;
            }
            if (seedHasDecade && candidateSets.hasDecade && seedDecade == candidateSets.decade) {
                content += decadeContrib;
            }
            if (seedDirectorVal > 0 && candidateSets.directorWeight > 0) {
                int matches = intersectionCountSorted(candidateSets.directors, seedSets.directors);
                if (matches > 0) {
                    double pair = candidateSets.directorWeight * seedDirectorVal;
                    for (int count = 0; count < matches; count++) content += pair;
                }
            }
            if (seedGenreNorm > 0 && candidateSets.genres.length > 0) {
                double candNorm = 0;
                for (String genre : candidateSets.genres) {
                    double weight = genreIdf.getOrDefault(genre, 1D);
                    candNorm += weight * weight;
                }
                if (candNorm > 0) {
                    double candDenom = Math.sqrt(candNorm);
                    int leftIdx = 0;
                    int rightIdx = 0;
                    while (leftIdx < candidateSets.genres.length && rightIdx < seedSets.genres.length) {
                        int cmp = candidateSets.genres[leftIdx].compareTo(seedSets.genres[rightIdx]);
                        if (cmp == 0) {
                            double candWeight = SCALE_GENRE * genreIdf.getOrDefault(candidateSets.genres[leftIdx], 1D) / candDenom;
                            content += candWeight * seedGenreVec[rightIdx];
                            leftIdx++;
                            rightIdx++;
                        } else if (cmp < 0) {
                            leftIdx++;
                        } else {
                            rightIdx++;
                        }
                    }
                }
            }
            if (seedLanguageVal > 0 && candidateSets.languageWeight > 0) {
                int matches = intersectionCountSorted(candidateSets.languages, seedLanguages);
                if (matches > 0) {
                    double pair = candidateSets.languageWeight * seedLanguageVal;
                    for (int count = 0; count < matches; count++) content += pair;
                }
            }
            if (seedRegionVal > 0 && candidateSets.regionWeight > 0) {
                int matches = intersectionCountSorted(candidateSets.regions, seedRegions);
                if (matches > 0) {
                    double pair = candidateSets.regionWeight * seedRegionVal;
                    for (int count = 0; count < matches; count++) content += pair;
                }
            }
            double quality = candidateSets.quality;
            double heat = candidateSets.heat;
            double score = .55 * content + .15 * quality + .10 * heat;
            scored.add(new Scored(candidate, null, candidateSets, score, content, 0D, quality, heat));
        }
        scored.sort(Comparator.comparingDouble(Scored::score).reversed().thenComparing(item -> item.movie().id()));
        List<Scored> selected = diversifyScored(scored, safeLimit);
        List<Film> result = new ArrayList<>(selected.size());
        for (Scored item : selected) result.add(item.movie());
        return List.copyOf(result);
    }

    private static List<Scored> diversifyScored(List<Scored> input, int limit) {
        int poolSize = Math.min(300, input.size());
        if (poolSize == 0) return List.of();
        Scored[] pool = new Scored[poolSize];
        FilmSets[] poolSets = new FilmSets[poolSize];
        for (int index = 0; index < poolSize; index++) {
            Scored item = input.get(index);
            pool[index] = item;
            poolSets[index] = item.sets() != null ? item.sets() : FilmSets.of(item.movie());
        }
        double[] maxRedundancy = new double[poolSize];
        boolean[] used = new boolean[poolSize];
        List<Scored> selected = new ArrayList<>(Math.min(limit, poolSize));
        int lastPicked = -1;
        while (selected.size() < limit && selected.size() < poolSize) {
            if (lastPicked >= 0) {
                Film lastFilm = pool[lastPicked].movie();
                FilmSets lastSets = poolSets[lastPicked];
                String lastSeries = lastFilm.seriesName();
                for (int index = 0; index < poolSize; index++) {
                    if (used[index]) continue;
                    Film candidate = pool[index].movie();
                    double sim = similarity(poolSets[index], candidate.category(), lastSets, lastFilm.category());
                    String series = candidate.seriesName();
                    if (series != null && !series.isBlank() && series.equals(lastSeries)) {
                        sim = Math.max(sim, .95);
                    }
                    if (sim > maxRedundancy[index]) {
                        maxRedundancy[index] = sim;
                    }
                }
            }
            int bestIndex = -1;
            double bestValue = Double.NEGATIVE_INFINITY;
            for (int index = 0; index < poolSize; index++) {
                if (used[index]) continue;
                double diverse = .80 * pool[index].score() - .20 * maxRedundancy[index];
                if (diverse > bestValue) {
                    bestValue = diverse;
                    bestIndex = index;
                }
            }
            if (bestIndex < 0) break;
            used[bestIndex] = true;
            lastPicked = bestIndex;
            selected.add(pool[bestIndex]);
        }
        return List.copyOf(selected);
    }
}
