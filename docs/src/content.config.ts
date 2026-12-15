import { defineCollection } from 'astro:content';
import { glob } from 'astro/loaders';
import { z } from 'astro/zod';

const docs = defineCollection({
	loader: glob({ pattern: '**/*.md', base: './src/content/docs' }),
	schema: z.object({
		title: z.string(),
		description: z.string(),
		group: z.enum(['Guide', 'Integration', 'Reference']),
		order: z.number(),
		badge: z.string().optional(),
	}),
});

export const collections = { docs };
