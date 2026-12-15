import { getCollection, type CollectionEntry } from 'astro:content';

export type DocEntry = CollectionEntry<'docs'>;

export async function getOrderedDocs(): Promise<DocEntry[]> {
	const entries = await getCollection('docs');
	return entries.sort((a, b) => a.data.order - b.data.order);
}

export function getDocUrl(id: string): string {
	return id === 'getting-started' ? '/' : `/docs/${id}`;
}
