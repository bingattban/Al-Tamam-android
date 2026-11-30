"""Host-only key material validation against independently provisioned pins.
No generation, rotation or recovery on error. Files must be in a private directory.
Production KMS and independent pin lifecycle remain deployment requirements.
"""
import hashlib
import hmac
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from migration_reference_registry import require, digest
from migration_review_repository import private_read


class ReferenceKeys:
    def __init__(self, repository_key_path, repository_pin, signer_key_path, signer_pin,
                 signer_password=None, *, authority=None):
        require(repository_key_path!=signer_key_path)
        self._repository_path=repository_key_path
        self._signer_path=signer_key_path
        self._repository_pin=digest(repository_pin)
        self._signer_pin=digest(signer_pin)
        require(signer_password is None or type(signer_password) is bytes)
        self._password=signer_password
        from migration_reference_authority import DurableReferenceAuthority
        require(authority is None or isinstance(authority,DurableReferenceAuthority))
        self._authority=authority
        self.repository_key(); self.signer_key()

    @staticmethod
    def repository_fingerprint(key):
        return hashlib.sha256(b'AlTamam/repository-key/v1\0'+digest(key)).digest()

    def _check_authority(self, purpose, pin):
        if self._authority is not None: self._authority.require_key(purpose,pin)

    def repository_key(self):
        self._check_authority('repository',self._repository_pin)
        key=self._validate_repository(private_read(self._repository_path,32))
        self._check_authority('repository',self._repository_pin)
        return key

    def _validate_repository(self, raw):
        key=digest(raw)
        require(hmac.compare_digest(self.repository_fingerprint(key),self._repository_pin))
        return key

    def signer_key(self):
        self._check_authority('signer',self._signer_pin)
        key=self._validate_signer(private_read(self._signer_path,32*1024))
        self._check_authority('signer',self._signer_pin)
        return key

    def _validate_signer(self, raw):
        key=serialization.load_pem_private_key(raw,password=self._password)
        require(isinstance(key,rsa.RSAPrivateKey) and 3072<=key.key_size<=4096
                and key.public_key().public_numbers().e>=65537)
        fingerprint=hashlib.sha256(key.public_key().public_bytes(
            serialization.Encoding.DER,serialization.PublicFormat.SubjectPublicKeyInfo)).digest()
        require(hmac.compare_digest(fingerprint,self._signer_pin))
        return key

    @classmethod
    def recover_missing(cls, authority, purpose, target, candidate, authentication, authorize,
                        *, signer_password=None):
        """Restore the identical, non-revoked key only, to a missing private path.
        Caller must stop all workers; no automatic rotation or reactivation.
        Candidate is a private backup file, not a request payload.
        """
        from migration_reference_authority import DurableReferenceAuthority
        from migration_review_repository import publish_new
        require(isinstance(authority,DurableReferenceAuthority) and
                purpose in ('repository','signer') and callable(authorize))
        pin=authority.repository_pin if purpose=='repository' else authority.signer_pin
        require(authorize(authentication,purpose,pin,target) is True)
        authority.require_key(purpose,pin)
        # Validate the exact bytes that will be published, without loading the missing target.
        verifier=cls.__new__(cls)
        verifier._repository_pin=authority.repository_pin
        verifier._signer_pin=authority.signer_pin
        verifier._password=signer_password
        raw=private_read(candidate,32 if purpose=='repository' else 32*1024)
        validate=verifier._validate_repository if purpose=='repository' else verifier._validate_signer
        validate(raw)
        authority.require_key(purpose,pin)
        publish_new(target,raw)
        authority.require_key(purpose,pin)
        validate(private_read(target,32 if purpose=='repository' else 32*1024))

    def open_repository(self, directory, trusted_pins):
        from migration_review_repository import ReviewBundleRepository
        return ReviewBundleRepository(directory,self.repository_key(),trusted_pins,
                                      key_guard=self.repository_key)

    def open_signer(self, cutover, authorize, reviewer):
        from migration_reference_cutover import RegistryCutover
        from migration_reference_signer import ReferenceSigner
        from migration_review_bridge import JvmReviewBridge
        require(isinstance(cutover,RegistryCutover) and isinstance(reviewer,JvmReviewBridge))
        return ReferenceSigner(cutover.open_active(),self.signer_key(),authorize,
                               reviewer=reviewer,key_guard=self.signer_key)
