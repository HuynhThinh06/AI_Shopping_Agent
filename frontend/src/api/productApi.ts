import { apiClient } from './client';
import type { ProductDetailDTO, ProductPriceHistoryDTO } from '../types/product';

export const productApi = {
  getProductById: async (id: number): Promise<ProductDetailDTO> => {
    const response = await apiClient.get<ProductDetailDTO>(`/products/${id}`);
    return response.data;
  },
  getFeaturedProducts: async (limit: number = 8): Promise<ProductDetailDTO[]> => {
    const response = await apiClient.get<ProductDetailDTO[]>('/products/featured', { params: { limit } });
    return response.data;
  },
  getPriceHistory: async (id: number, days: number = 30): Promise<ProductPriceHistoryDTO> => {
    const response = await apiClient.get<ProductPriceHistoryDTO>(`/products/${id}/price-history`, {
      params: { days },
    });
    return response.data;
  },
  askAi: async (
    id: number,
    question: string
  ): Promise<{ answer: string; source: string; model: string }> => {
    const response = await apiClient.post<{ answer: string; source: string; model: string }>(
      `/products/${id}/ask-ai`,
      { question }
    );
    return response.data;
  },
};
