// Mirrors the backend DTOs (BigDecimal -> number, Instant -> ISO string).
export interface Page<T> { items: T[]; page: number; size: number; totalElements: number; totalPages: number }

export interface User { id: string; email: string; displayName: string; phone: string | null; countryCode: string | null; roles: string[]; emailVerified: boolean }
export interface TokenResponse { accessToken: string; expiresIn: number; refreshToken: string; user: User }

export interface Category { id: string; name: string; parentId: string | null }
export interface Variant { id: string; name: string }
export interface Product { id: string; name: string; brand: string | null; description: string | null; categoryName: string | null; images: string[]; variants: Variant[] }
export interface Listing { id: string; variantId: string; storeHost: string; canonicalUrl: string; title: string; advertisedPrice: number | null; currency: string | null }

export interface Tier { minQuantity: number; unitPrice: number; current?: boolean }
export interface NextTier { minQuantity: number; unitPrice: number; unitsToUnlock: number; savingPerUnit: number }
export interface Group {
  id: string; title: string; description: string | null; status: string; productId: string; productName: string; brand: string | null; variantName: string;
  organizer: { id: string; displayName: string };
  targetQuantity: number; committedQuantity: number; participantCount: number; minParticipants: number; maxQuantity: number | null; maxQuantityPerUser: number | null;
  progressPercent: number; remainingToTarget: number; unitLabel: string; currency: string;
  retailUnitPrice: number | null; tiers: Tier[]; currentUnitPrice: number; nextTier: NextTier | null; estimatedSavingPerUnit: number | null; sharedCostTotal: number;
  platformFeePercent: number; platformFeeFixed: number; lockPolicy: 'ON_TARGET' | 'AT_DEADLINE'; deadline: string; paymentDeadline: string | null;
  fulfillmentType: 'DELIVERY' | 'PICKUP'; pickupLocation: string | null; deliveryRegion: string | null;
  finalUnitPrice: number | null; failureReason: string | null; acceptedQuoteId: string | null;
}
export interface Participant { userId: string; displayName: string; quantity: number; commitmentStatus: string }

export interface Cost { unitPrice: number; goodsTotal: number; sharedCostShare: number; platformFee: number; total: number; binding: boolean }
export interface Commitment { id: string; groupId: string; quantity: number; unitLabel: string; currency: string; status: string; cost: Cost | null; createdAt: string; paymentIntentId: string | null }

export interface PaymentIntent { id: string; commitmentId: string; groupId: string; amount: number; currency: string; status: string; simulated: boolean; expiresAt: string | null }

export interface Shipment { id: string; carrier: string | null; trackingNumber: string | null; status: string; shippedAt: string | null; estimatedDelivery: string | null; deliveredAt: string | null }
export interface OrderException { id: string; orderId: string; type: string; description: string | null; status: string; createdAt: string }
export interface Order {
  id: string; groupId: string; groupTitle: string; status: string; quantity: number; allocatedQuantity: number; amountPaid: number; currency: string;
  fulfillmentType: 'DELIVERY' | 'PICKUP'; deliveryAddress: Record<string, string> | null; pickupLocation: string | null; deliveredAt: string | null; createdAt: string;
  shipments: Shipment[]; exceptions: OrderException[];
}
export interface Address { id: string; label: string | null; recipientName: string; line1: string; city: string; countryCode: string; phone: string | null; isDefault: boolean }
export interface Notification { id: string; type: string; title: string; body: string; data: { groupId?: string; orderId?: string } | null; readAt: string | null; createdAt: string }
