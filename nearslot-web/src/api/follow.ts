/**
 * 社交关系接口（FR-8 / ADR-028 / BL-FE-02）。
 *
 * 后端契约（FollowController）：
 *   POST /api/v1/follows/{targetUserId}?follow=  关注/取关（幂等，返回是否变化）
 *   GET  /api/v1/follows/{targetUserId}/status   是否已关注
 *   GET  /api/v1/follows/following               我的关注 ID 列表
 *   GET  /api/v1/follows/followers               我的粉丝 ID 列表
 *   GET  /api/v1/follows/stat                    社交统计（冗余计数，不 COUNT）
 *
 * 实测契约：stat 返回 {userId, followingCount, followerCount, blogCount, likedReceived}。
 */
import http from "@/utils/request";

export interface FollowStat {
  userId: string;
  followingCount: number;
  followerCount: number;
  blogCount: number;
  likedReceived: number;
}

export function fetchStat(): Promise<FollowStat> {
  return http.get<FollowStat>("/follows/stat");
}

export function fetchFollowing(): Promise<string[]> {
  return http.get<string[]>("/follows/following");
}

export function fetchFollowers(): Promise<string[]> {
  return http.get<string[]>("/follows/followers");
}

/** 关注/取关：返回 true=状态发生变化，false=本来就是该状态（幂等） */
export function setFollow(targetUserId: string, isFollow: boolean): Promise<boolean> {
  return http.post<boolean>(`/follows/${targetUserId}?follow=${isFollow}`);
}

export function fetchFollowingStatus(targetUserId: string): Promise<boolean> {
  return http.get<boolean>(`/follows/${targetUserId}/status`);
}
