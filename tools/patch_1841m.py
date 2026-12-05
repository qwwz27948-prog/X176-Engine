#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""patch_1841m.py —— X176 Freedom 1.8.41 WarmBody R4_Clean → Maintain 1
作者：GLM AI(Srosx)   日期：2026-10-06   授权：Coolk 2026-10-06（终审报告六项裁决之 2/3）

三组改动（全部由 verify_1841m.py 复验）：
  M1 双基址归一化：9 处定义剥基址 + 1 处保基址护栏注释 + 1 处约定注释更新
  M2 TABLE 曲线读写错位修复（现行 bug）：s_p_table 读侧 cb[i0] → S_CURVE[cb+i0]
  M3 s_p_tap 调制分支死三元消解（外层分支已保证 mid>=0，62 单位/样本，Substance 口径）

纪律：锚文本精确替换，每处断言恰好命中 1 次；缺锚 / 多锚响亮死，绝不静默半成功。
"""
import hashlib, sys, os

SRC = 'X176_Freedom_1.8.41_WarmBody_R4_Clean.txt'
DST = 'X176_Freedom_1.8.41_WarmBody_Maintain.txt'

# (tag, old, new) —— 锚文本逐字取自 R4_Clean 源码
EDITS = [
    # ---- M1：剥基址（9 处定义）----
    ('M1-a s_add_tap tbs 剥 S_TAP',
     '    tbs = S_TAP + s_sub(st) * TAP_MAX * S_TAP_STRIDE;',
     '    tbs = s_sub(st) * TAP_MAX * S_TAP_STRIDE;'),
    ('M1-b s_add_fdn dst 剥 S_FDN',
     '    dst = S_FDN + s_sub(st) * FDN_N_MAX * S_FDN_STRIDE;',
     '    dst = s_sub(st) * FDN_N_MAX * S_FDN_STRIDE;'),
    ('M1-c s_add_fdn mbase 剥 S_MTX',
     '    mbase = S_MTX + s_sub(st) * FDN_N_MAX * FDN_N_MAX;',
     '    mbase = s_sub(st) * FDN_N_MAX * FDN_N_MAX;'),
    ('M1-d FDN 谱半径迭代 tb0 剥 S_TMP',
     '      tb0 = S_TMP + s_busof(st) * 64.0; tb1 = tb0 + nn;',
     '      tb0 = s_busof(st) * 64.0; tb1 = tb0 + nn;'),
    ('M1-e s_add_band dst 剥 S_BAND',
     '    dst = S_BAND + s_sub(st) * BAND_MAX * S_BAND_STRIDE;',
     '    dst = s_sub(st) * BAND_MAX * S_BAND_STRIDE;'),
    ('M1-f s_add_reso dst 剥 S_RESO',
     '    dst = S_RESO + s_sub(st) * MODE_MAX * S_MODE_STRIDE;',
     '    dst = s_sub(st) * MODE_MAX * S_MODE_STRIDE;'),
    ('M1-g s_add_table cbs 剥 S_CURVE',
     '    cbs = S_CURVE + s_sub(st) * CURVE_N;',
     '    cbs = s_sub(st) * CURVE_N;'),
    ('M1-h XOVER setter bp 剥 S_XO',
     '    bp = S_XO + s_sub(st) * XO_BAND_MAX * S_XO_STRIDE;',
     '    bp = s_sub(st) * XO_BAND_MAX * S_XO_STRIDE;'),
    ('M1-i s_finalize XOVER 清零 bp 剥 S_XO',
     '      bp = S_XO + (k * STAGE_MAX + j) * XO_BAND_MAX * S_XO_STRIDE;',
     '      bp = (k * STAGE_MAX + j) * XO_BAND_MAX * S_XO_STRIDE;'),
    # ---- M1：保基址护栏 + 约定注释 ----
    ('M1-j S_ST_A9 保基址护栏注释',
     '// 运行期 tb 基址（配置期预算）',
     '// 运行期 tb 基址（配置期预算；var-as-base：运行期 tb[k]/tb[j] 值即绝对地址，基址必须保留，与 s_add_* 剥基址方向相反）'),
    ('M1-k 槽位约定注释更新',
     '（约定：A1 = 子表基址）',
     '（约定：A1/A4 等子表槽存纯偏移，配 S_表[槽+下标] 用；A9 例外存 S_TMP 绝对地址）'),
    # ---- M2：TABLE 读侧统一表形式（修现行 bug）----
    ('M2-a s_p_table yl 改 S_CURVE[cb+i0]',
     '  yl = cb[i0] + (cb[i0 + 1.0] - cb[i0]) * fr;',
     '  yl = S_CURVE[cb + i0] + (S_CURVE[cb + i0 + 1.0] - S_CURVE[cb + i0]) * fr;'),
    ('M2-b s_p_table yr 改 S_CURVE[cb+i0]',
     '  yr = cb[i0] + (cb[i0 + 1.0] - cb[i0]) * fr;',
     '  yr = S_CURVE[cb + i0] + (S_CURVE[cb + i0 + 1.0] - S_CURVE[cb + i0]) * fr;'),
    # ---- M3：死三元直消 + 设计注释更新 ----
    ('M3-a s_p_tap 调制分支死三元',
     '      d = S_TAP[tb + S_TAP_D] + (mid >= 0.0 ? mv * S_TAP[tb + S_TAP_M] * mdep : 0.0);',
     '      d = S_TAP[tb + S_TAP_D] + mv * S_TAP[tb + S_TAP_M] * mdep;'),
    ('M3-b 调制路径注释更新',
     '  //   调制路径保持原样。',
     '  //   调制路径 mid ≥ 0 已由本分支保证，抽头级不再重复判定。'),
]

LOG_BLOCK = '''// [1.8.41 Maintain 1]（GLM AI(Srosx)）运行期子表基址归一 + TABLE 曲线读写错位修复（现行 bug）+ 调制死三元消解；默认预设与 Substance 总线口径均与 R4_Clean 逐位一致
//  * 基址归一：S_TAP/S_FDN/S_MTX/S_BAND/S_RESO/S_CURVE/S_XO 的子表偏移变量、FDN 谱半径迭代的 S_TMP 暂存、
//    s_finalize 的 XOVER 状态清零，一律不再预加基址——此前整族"槽存基址 + 表[槽+下标]"实际落在 2×基址的声明区之外
//    （读写两侧同构，故无音染；但数据住在池外、声明区整段空转，落点 ~6.9e5 依赖宿主内存余量）。
//    例外：S_ST_A9 保留 S_TMP 基址——运行期 tb[k]/tb[j] 是 var-as-base 习语（值即绝对地址），方向与其余相反。
//  * TABLE bug：s_add_table 写侧 S_CURVE[cbs+k] 双基址、s_p_table 读侧 cb[i0] 单基址——曲线写进 2×S_CURVE 区、
//    从声明区读到全零，TABLE 自引入起输出恒为 dry-only。修复 = 读侧统一 S_CURVE[cb+i0]。此为行为变化，
//    仅影响配置了 TABLE 的总线；默认 WarmBody 与 Substance 配置均不含 TABLE，故两者渲染逐位不变。
//  * 死三元：s_p_tap 调制分支内每抽头的 mid>=0.0 判定（外层分支已保证恒真）直消，Substance 口径省 62 单位/样本。
//  * 验证：patch_1841m.py（锚文本精确替换 + 计数断言）/ verify_1841m.py（默认 + Substance + TABLE/XO/RESO/FDN3
//    场景矩阵逐位对拍、内存峰值归位断言、lint 0/0）；samecode 差异块恰为 12，全部对应上列改动。
'''

def main():
    src = open(SRC, encoding='utf-8').read()
    for tag, old, new in EDITS:
        n = src.count(old)
        assert n == 1, '锚文本命中 %d 次（应为 1）：%s' % (n, tag)
        src = src.replace(old, new)
    # 版本行
    old_v = 'version: X176 Freedom 1.8.41 Core (Unified 4-Stage Parallel Architecture + Sound-Editing Bus, Free-Node Master) / Tuning: Warm Body v1 / Opt: P-D7/P-D8'
    new_v = old_v + ' / Maintain 1'
    assert src.count(old_v) == 1, '版本行锚缺失'
    src = src.replace(old_v, new_v)
    # 日志块插到 [1.8.41 协作规范] 之前（新块在上）
    anchor = '// [1.8.41 协作规范]'
    assert src.count(anchor) == 1, '日志插入锚缺失'
    src = src.replace(anchor, LOG_BLOCK + '// ' + '=' * 72 + '\n' + anchor)
    open(DST, 'w', encoding='utf-8').write(src)
    h = hashlib.md5(src.encode('utf-8')).hexdigest()
    print('产物：%s（%d 行）' % (DST, src.count('\n') + 1))
    print('md5：%s' % h)
    print('基座：%s md5：%s' % (SRC, hashlib.md5(open(SRC, 'rb').read()).hexdigest()))

if __name__ == '__main__':
    main()
