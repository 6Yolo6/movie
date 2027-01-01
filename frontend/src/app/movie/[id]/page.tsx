import { notFound } from 'next/navigation';
import PageNotice from '@/components/PageNotice';
import { connection } from 'next/server';
import { MovieDetailDTO } from '@/types';
import MovieDetailClient from './MovieDetailClient';

export const revalidate = 60;

export async function generateStaticParams() {
    return [];
}

const API_BASE = process.env.INTERNAL_API_URL
    || process.env.NEXT_PUBLIC_API_URL
    || (process.env.NODE_ENV === 'production' ? 'http://backend:8880' : 'http://localhost:8880');

async function getMovie(id: string): Promise<{ data: MovieDetailDTO | null; status: number }> {
    try {
        const res = await fetch(`${API_BASE}/api/movies/${encodeURIComponent(id)}`, {
            next: { revalidate: 60 },
        });

        if (!res.ok) {
            return { data: null, status: res.status };
        }

        return { data: await res.json(), status: res.status };
    } catch (error) {
        console.error('Failed to fetch movie', error);
        return { data: null, status: -1 };
    }
}

export default async function MoviePage({ params }: { params: Promise<{ id: string }> }) {
    const { id } = await params;
    const { data, status } = await getMovie(id);

    if (!data) {
        if (status === 404) {
            return notFound();
        }
        await connection();
        return <PageNotice title="library.unavailable" />;
    }

    return <MovieDetailClient key={data.movie.id} data={data} />;
}
