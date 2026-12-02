import { apiClient } from './client';

export interface ToggleFavoriteResponse {
  productId: number;
  isFavorite: boolean;
  message: string;
}

export async function fetchUserFavoriteIds(): Promise<number[] | null> {
  try {
    const res = await apiClient.get<number[]>('/favorites');
    return Array.isArray(res.data) ? res.data : [];
  } catch (err) {
    console.warn('[Favorites API] Failed to fetch favorites from backend:', err);
    return null;
  }
}

export async function toggleUserFavorite(productId: number): Promise<boolean> {
  try {
    const res = await apiClient.post<ToggleFavoriteResponse & { favorite?: boolean }>('/favorites/toggle', {
      productId,
    });
    return Boolean(res.data.isFavorite ?? res.data.favorite);
  } catch (err) {
    console.error('[Favorites API] Failed to toggle favorite:', err);
    throw err;
  }
}

export async function removeUserFavorite(productId: number): Promise<void> {
  try {
    await apiClient.delete(`/favorites/${productId}`);
  } catch (err) {
    console.error('[Favorites API] Failed to delete favorite:', err);
  }
}
