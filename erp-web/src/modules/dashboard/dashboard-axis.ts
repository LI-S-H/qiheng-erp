/** 保留首末日期，并在真实数据点上尽量均匀取值，避免标签过密。 */
export function dateAxisIndexes(count: number, availableWidth: number, minimumSpacing: number): number[] {
  if (count <= 0) return [];
  if (count === 1) return [0];
  const step = Math.max(1, Math.ceil(minimumSpacing * (count - 1) / Math.max(availableWidth, 1)));
  const slots = Math.max(2, Math.min(count, Math.floor((count - 1) / step) + 1));
  return Array.from({ length: slots }, (_, index) => Math.round(index * (count - 1) / (slots - 1)));
}
