# -*- coding: utf-8 -*-
"""
pikepdf 兼容层（纯 Python，依赖 pypdf）
====================================
jmcomic 的 img2pdf 插件在设置 PDF 密码时调用：
    import pikepdf
    with pikepdf.open(path, allow_overwriting_input=True) as pdf:
        pdf.save(path, encryption=pikepdf.Encryption(user=pw, owner=pw))

Chaquopy 的 Android 轮子索引里没有 pikepdf（依赖 qpdf C++ 库），因此这里用
纯 Python 的 pypdf 实现 jmcomic 用到的极小子集，让“带密码的 PDF”在手机上可用。
采用 RC4-128 加密（无需 cryptography 等原生扩展，pypdf 自带纯 Python 实现）。
"""
from __future__ import annotations

import io
import os
import builtins


class Encryption:
    def __init__(self, user: str = "", owner: str | None = None, **kwargs):
        self.user = user or ""
        self.owner = owner if owner is not None else self.user


class _Pdf:
    def __init__(self, path: str):
        self.path = path

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc_val, exc_tb):
        return False

    def close(self):
        pass

    def save(self, path: str, encryption: "Encryption | None" = None):
        from pypdf import PdfReader, PdfWriter

        # 先把原文件完整读入内存，再写回同一路径，避免边读边写损坏文件
        with builtins.open(self.path, "rb") as f:
            data = f.read()
        reader = PdfReader(io.BytesIO(data))
        writer = PdfWriter(clone_from=reader)
        if encryption is not None:
            user = str(getattr(encryption, "user", "") or "")
            owner = str(getattr(encryption, "owner", "") or user)
            writer.encrypt(user_password=user, owner_password=owner, algorithm="RC4-128")
        out_path = path
        tmp_path = out_path + ".encrypt.tmp"
        try:
            with builtins.open(tmp_path, "wb") as f:
                writer.write(f)
            if os.path.getsize(tmp_path) <= 0:
                raise RuntimeError("PDF 加密输出为空")
            os.replace(tmp_path, out_path)
        except BaseException:
            try:
                if os.path.exists(tmp_path):
                    os.remove(tmp_path)
            except OSError:
                pass
            raise


def open(path: str, allow_overwriting_input: bool = False, **kwargs) -> _Pdf:
    if not os.path.isfile(path):
        raise FileNotFoundError(path)
    return _Pdf(path)
