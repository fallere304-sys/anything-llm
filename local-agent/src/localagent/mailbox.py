"""メールの窓口（Rの「承認をメールの返信で受ける」考え方を、こちらの作りで書き直したもの）。
持ち主のアドレスからの指示・承認だけを受け付ける。ほかの宛先へは、何も送らない（X4）。"""

from __future__ import annotations

import email
import email.utils
import imaplib
import re
import smtplib
import unicodedata
from dataclasses import dataclass
from email.message import EmailMessage
from typing import Protocol

from .agent import submit_task
from .notify import Notifier
from .secrets_guard import Vault
from .store import Store

APPROVAL_LINE = re.compile(r"^(承認|却下|APPROVE|REJECT)\s+([A-Z2-9]{8})$", re.I)
TAG = "[localagent]"


@dataclass
class Mail:
    message_id: str
    from_addr: str
    subject: str
    body: str


class Mailbox(Protocol):
    def fetch_unseen(self) -> list[Mail]: ...
    def send(self, to: str, subject: str, body: str) -> None: ...


class MemoryMailbox:
    """試験用。"""

    def __init__(self) -> None:
        self.inbox: list[Mail] = []
        self.sent: list[tuple[str, str, str]] = []

    def fetch_unseen(self) -> list[Mail]:
        out, self.inbox = self.inbox, []
        return out

    def send(self, to: str, subject: str, body: str) -> None:
        self.sent.append((to, subject, body))


class GmailMailbox:
    """実際のGmail（IMAP/SMTP、標準ライブラリのみ）。**実機・実アカウントでは未確認**。"""

    def __init__(self, bot: str, vault: Vault | None = None) -> None:
        self.bot, self.vault = bot, vault or Vault()

    def _password(self) -> str:
        return self.vault.resolve("{{secret:GMAIL_APP_PASSWORD}}")

    def fetch_unseen(self) -> list[Mail]:
        out: list[Mail] = []
        with imaplib.IMAP4_SSL("imap.gmail.com", 993) as m:
            m.login(self.bot, self._password())
            m.select("INBOX")
            _, data = m.search(None, "UNSEEN")
            for num in data[0].split():
                _, parts = m.fetch(num, "(BODY.PEEK[])")
                msg = email.message_from_bytes(parts[0][1])
                body = ""
                for part in msg.walk():
                    if part.get_content_type() == "text/plain":
                        body = part.get_payload(decode=True).decode(part.get_content_charset() or "utf-8", "replace")
                        break
                out.append(Mail(msg.get("Message-ID", f"imap:{num.decode()}"), email.utils.parseaddr(msg.get("From", ""))[1].lower(),
                                msg.get("Subject", ""), body))
                m.store(num, "+FLAGS", "\\Seen")
        return out

    def send(self, to: str, subject: str, body: str) -> None:
        msg = EmailMessage()
        msg["From"], msg["To"], msg["Subject"] = self.bot, to, subject
        msg.set_content(body)
        with smtplib.SMTP_SSL("smtp.gmail.com", 465) as s:
            s.login(self.bot, self._password())
            s.send_message(msg)


def first_line(body: str) -> str:
    """返信の最初の（空でない）行。全角を半角にそろえ、引用（>）より前だけを見る。"""
    for line in body.splitlines():
        line = unicodedata.normalize("NFKC", line).strip()
        if line:
            return line
    return ""


class MailChannel:
    def __init__(self, store: Store, mailbox: Mailbox, owner: str, notifier: Notifier) -> None:
        self.store, self.mailbox, self.owner, self.notifier = store, mailbox, owner.lower(), notifier
        notifier.sinks.append(self._to_owner)

    def _to_owner(self, title: str, body: str, kind: str) -> None:
        """持ち主宛て（登録した1つのアドレス）にだけ送る。"""
        self.mailbox.send(self.owner, f"{TAG} {title}", body + ("\n\n承認は、このメールに返信し、1行目に「承認 ○○○○○○○○」だけを書いてください。" if kind == "approval" else ""))

    def poll(self) -> dict:
        stats = {"tasks": 0, "decisions": 0, "ignored": 0, "unclear": 0, "refused": 0}
        for mail in self.mailbox.fetch_unseen():
            if mail.from_addr.lower() != self.owner:  # 持ち主以外は、読まず・返さず・記録だけ。
                self.store.audit("mail_ignored", None, "持ち主以外からのメール")
                stats["ignored"] += 1
                continue
            line = first_line(mail.body)
            m = APPROVAL_LINE.match(line)
            if m:
                verb = "approve" if m.group(1) in ("承認",) or m.group(1).upper() == "APPROVE" else "reject"
                result = self.store.decide(m.group(2).upper(), verb == "approve")
                self.mailbox.send(self.owner, f"{TAG} 返信を受け取りました", f"結果: {result}")
                stats["decisions"] += 1
            elif TAG in mail.subject and "承認" in mail.subject:
                # 承認の依頼への返信だが、1行目の形が違う。新しい依頼とも却下とも扱わず、書き方を案内する（承認の依頼は期限まで有効）。
                self.mailbox.send(self.owner, f"{TAG} 承認の書き方をご確認ください",
                                  "返信の1行目に「承認 ○○○○○○○○」（メールにある8文字）だけを書いてください。挨拶や署名は2行目以降にお願いします。まだ何も実行していません。")
                stats["unclear"] += 1
            else:
                try:
                    job_id, created = submit_task(self.store, f"{mail.subject}\n{mail.body}".strip(), dedupe_key=f"mail:{mail.message_id}")  # 同じメールは二度実行しない。
                    stats["tasks"] += int(created)
                    if created:
                        self.mailbox.send(self.owner, f"{TAG} 依頼 #{job_id} を受け付けました", "進み具合と結果は、このアドレスにお知らせします。")
                except ValueError as e:
                    self.mailbox.send(self.owner, f"{TAG} 受け付けませんでした", str(e))
                    stats["refused"] += 1
        return stats
