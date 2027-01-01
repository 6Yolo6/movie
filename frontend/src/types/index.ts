export interface MovieMetadata {
    category: string;
    id: string;
    tmdbId?: number;
    tmdbType?: string;
    titleCn: string;
    titleEn: string;
    year: number;
    runtime: string;
    directors: string[];
    actors: string[];
    genres: string[];
    regions: string[];
    languages: string[];
    releaseDates: string;
    aliases: string;
    posterUrl: string;
    doubanScore: number;
    imdbScore: number;
    tmdbPopularity?: number;
    tmdbVoteAverage?: number;
    rtScore: string;
    summary: string;
    status?: string;
    resourceStatus?: string;
    popularity?: number;
    seriesName?: string;
    season?: number;
    tmdbLastSyncAt?: string;
    createdAt?: string;
    updatedAt?: string;
    deletedAt?: string;
}

export type MovieCardData = Pick<MovieMetadata, 'id' | 'titleCn' | 'titleEn' | 'category' | 'posterUrl' | 'year'
    | 'regions' | 'genres' | 'popularity' | 'tmdbPopularity' | 'doubanScore' | 'imdbScore' | 'tmdbVoteAverage'>;

export type MovieHeroData = MovieCardData & Partial<Pick<MovieMetadata, 'summary'>>;

export interface ResourceLink {
    id: number;
    movieId: string;
    name?: string;
    type: string;
    provider: string;
    url: string;
    code: string;
    uploaderId?: number;
    remark: string;
    auditStatus: number;
    createdAt?: string;
    updatedAt?: string;
    deletedAt?: string;
    status?: string;
    linkStatus?: string;
    reportCount?: number;
    quality?: string;
    subtitle?: string;
    fileSize?: string;
    versionNote?: string;
    rejectReason?: string;
    movieTitle?: string;
    uploaderName?: string;
}

export interface MovieDetailDTO {
    movie: MovieMetadata;
    resources: ResourceLink[];
}

export interface HotItem {
    movie: MovieCardData;
    favoriteCount: number;
    rankSource?: string;
}

export interface FavoriteItem {
    movie: MovieCardData;
    favoritedAt: string;
}

export interface UserNotification {
    id: number;
    userId: number;
    type: string;
    title: string;
    content?: string;
    targetType?: string;
    targetId?: string;
    readFlag: boolean;
    createdAt?: string;
}

export interface ResourceReport {
    id: number;
    resourceId: number;
    userId: number;
    reason?: string;
    status: string;
    createdAt?: string;
    handledAt?: string;
    movieId?: string;
    movieTitle?: string;
    resourceName?: string;
    provider?: string;
    url?: string;
    linkStatus?: string;
    uploaderName?: string;
    reporterName?: string;
}
