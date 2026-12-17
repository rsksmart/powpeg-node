package co.rsk.federate.btcreleaseclient;

import static co.rsk.federate.EventsTestUtils.*;
import static co.rsk.federate.signing.PowPegNodeKeyId.BTC;
import static co.rsk.federate.signing.utils.TestUtils.*;
import static co.rsk.peg.bitcoin.BitcoinUtils.addSpendingFederationBaseScript;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import co.rsk.bitcoinj.core.*;
import co.rsk.bitcoinj.params.MainNetParams;
import co.rsk.bitcoinj.script.*;
import co.rsk.core.RskAddress;
import co.rsk.crypto.Keccak256;
import co.rsk.federate.FederatorSupport;
import co.rsk.federate.btcreleaseclient.cache.PegoutSignedCache;
import co.rsk.federate.btcreleaseclient.cache.PegoutSignedCacheImpl;
import co.rsk.federate.config.PowpegNodeSystemProperties;
import co.rsk.federate.signing.*;
import co.rsk.federate.signing.hsm.HSMClientException;
import co.rsk.federate.signing.hsm.SignerException;
import co.rsk.federate.signing.hsm.client.HSMBookkeepingClient;
import co.rsk.federate.signing.hsm.client.HSMSignature;
import co.rsk.federate.signing.hsm.client.HSMSigningClient;
import co.rsk.federate.signing.hsm.client.HSMSigningClientProvider;
import co.rsk.federate.signing.hsm.message.*;
import co.rsk.federate.signing.hsm.requirements.ReleaseRequirementsEnforcer;
import co.rsk.federate.signing.utils.TestUtils;
import co.rsk.net.NodeBlockProcessor;
import co.rsk.peg.*;
import co.rsk.peg.bitcoin.BitcoinUtils;
import co.rsk.peg.bitcoin.FlyoverRedeemScriptBuilderImpl;
import co.rsk.peg.bitcoin.UtxoUtils;
import co.rsk.peg.constants.BridgeConstants;
import co.rsk.peg.federation.*;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import co.rsk.peg.federation.constants.FederationConstants;
import co.rsk.peg.federation.constants.FederationMainNetConstants;
import org.ethereum.config.Constants;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.core.*;
import org.ethereum.crypto.ECKey;
import org.ethereum.db.*;
import org.ethereum.facade.Ethereum;
import org.ethereum.listener.EthereumListener;
import org.ethereum.util.ByteUtil;
import org.ethereum.vm.DataWord;
import org.ethereum.vm.LogInfo;
import org.ethereum.vm.PrecompiledContracts;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.spongycastle.util.encoders.Hex;

class BtcReleaseClientTest {
    private static final Duration PEGOUT_SIGNED_CACHE_TTL = Duration.ofMinutes(30);
    private static final List<BtcECKey> erpFedKeys = Arrays.stream(new String[]{
        "03b9fc46657cf72a1afa007ecf431de1cd27ff5cc8829fa625b66ca47b967e6b24",
        "029cecea902067992d52c38b28bf0bb2345bda9b21eca76b16a17c477a64e43301",
        "03284178e5fbcc63c54c3b38e3ef88adf2da6c526313650041b0ef955763634ebd",
    }).map(hex -> BtcECKey.fromPublicOnly(Hex.decode(hex))).toList();

    private static PowpegNodeSystemProperties powpegNodeSystemProperties;
    private static Constants constants;

    private final Block bestBlock = mock(Block.class);
    private final Keccak256 rskBlockHash = createHash(123);
    private final NetworkParameters params = MainNetParams.get();
    private final BridgeConstants bridgeConstants = Constants.mainnet().bridgeConstants;

    private ReceiptStore receiptStore;
    private BlockStore blockStore;
    private BtcReleaseClient client;
    private FederatorSupport federatorSupport;
    private ECDSASigner signer;
    private HSMSigningClient hsmClient;

    @BeforeEach
    void setup() {
        constants = Constants.mainnet();
        receiptStore = mock(ReceiptStore.class);
        blockStore = mock(BlockStore.class);
        federatorSupport = mock(FederatorSupport.class);
        signer = mock(ECDSASigner.class);
        hsmClient = mock(HSMSigningClient.class);

        long blockNumber = 5_000L;
        when(bestBlock.getNumber()).thenReturn(blockNumber);
        when(bestBlock.getHash()).thenReturn(rskBlockHash);
        when(blockStore.getBlockByHash(rskBlockHash.getBytes())).thenReturn(bestBlock);
        when(blockStore.getChainBlockByNumber(blockNumber)).thenReturn(bestBlock);
    }

    private void setUpSignerForEveryInput(BtcTransaction tx, BtcECKey privateKey) throws SignerException {
        for (int inputIndex = 0; inputIndex < tx.getInputs().size(); inputIndex++) {
            Sha256Hash sigHash = calculateInputSigHash(tx, inputIndex);
            ECKey.ECDSASignature ethSig = createTxSignature(tx, inputIndex, privateKey);
            doReturn(ethSig).when(signer).sign(
                eq(BTC.getKeyId()),
                argThat(message -> Arrays.equals(sigHash.getBytes(), message.getBytes()))
            );
        }
    }

    @Test
    void start_whenFederationMemberNotPartOfDesiredFederation_shouldNotObserveFederation() {
        // Arrange
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        Federation federation = TestUtils.createP2shP2wshErpFederation(params, 10);
        Federation otherFederation = TestUtils.createP2shP2wshErpFederation(params, 11);

        // Find the member that is part of otherFederation and not part of federation
        FederationMember federationMember = otherFederation.getMembers().stream()
            .filter(member -> !federation.isMember(member))
            .findFirst()
            .orElseThrow();

        doReturn(federationMember).when(federatorSupport).getFederationMember();

        Ethereum ethereum = mock(Ethereum.class);
        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        // Act & Assert
        assertDoesNotThrow(() -> btcReleaseClient.start(federation));
        verify(ethereum, never()).addListener(any());
    }

    @Test
    void if_start_not_called_rsk_blockchain_not_listened() {
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        Ethereum ethereum = mock(Ethereum.class);

        new BtcReleaseClient(
            ethereum,
            mock(FederatorSupport.class),
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        Mockito.verify(ethereum, never()).addListener(ArgumentMatchers.any(EthereumListener.class));
    }

    @Test
    void when_start_called_rsk_blockchain_is_listened() {
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        Ethereum ethereum = mock(Ethereum.class);

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        // keys generated with indexes from 0 to 4
        int fed1MembersCount = 5;
        List<BtcECKey> fed1Keys = new ArrayList<>();
        for (int i = 0; i < fed1MembersCount; i++) {
            String seed = "seed" + i;
            BtcECKey key = getBtcEcKeyFromSeed(seed);
            fed1Keys.add(key);
        }
        Federation fed1 = TestUtils.createStandardMultisigFederation(params, fed1Keys);
        FederationMember federationMember1 = fed1.getMembers().get(0);
        doReturn(federationMember1).when(federatorSupport).getFederationMember();
        btcReleaseClient.start(fed1);

        // keys generated with indexes from 1 to 5, making sure both feds have one member just part of them
        int fed2MembersCount = 5;
        List<BtcECKey> fed2Keys = new ArrayList<>();
        for (int i = 1; i < fed2MembersCount + 1; i++) {
            String seed = "seed" + i;
            BtcECKey key = getBtcEcKeyFromSeed(seed);
            fed2Keys.add(key);
        }
        Federation fed2 = TestUtils.createStandardMultisigFederation(params, fed2Keys);
        FederationMember federationMember2 = fed2.getMembers().get(0);
        doReturn(federationMember2).when(federatorSupport).getFederationMember();
        btcReleaseClient.start(fed2);

        verify(ethereum, Mockito.times(1)).addListener(ArgumentMatchers.any(EthereumListener.class));
    }

    @Test
    void if_stop_called_with_just_one_federation_rsk_blockchain_is_still_listened() {
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        Ethereum ethereum = mock(Ethereum.class);

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        // keys generated with indexes from 0 to 4
        int fed1MembersCount = 5;
        List<BtcECKey> fed1Keys = new ArrayList<>();
        for (int i = 0; i < fed1MembersCount; i++) {
            String seed = "seed" + i;
            BtcECKey key = getBtcEcKeyFromSeed(seed);
            fed1Keys.add(key);
        }
        Federation fed1 = TestUtils.createStandardMultisigFederation(params, fed1Keys);
        FederationMember federationMember1 = fed1.getMembers().get(0);
        doReturn(federationMember1).when(federatorSupport).getFederationMember();
        btcReleaseClient.start(fed1);

        // keys generated with indexes from 1 to 5, making sure both feds have one member just part of them
        int fed2MembersCount = 5;
        List<BtcECKey> fed2Keys = new ArrayList<>();
        for (int i = 1; i < fed2MembersCount + 1; i++) {
            String seed = "seed" + i;
            BtcECKey key = getBtcEcKeyFromSeed(seed);
            fed2Keys.add(key);
        }
        Federation fed2 = TestUtils.createStandardMultisigFederation(params, fed2Keys);
        FederationMember federationMember2 = fed2.getMembers().get(0);
        doReturn(federationMember2).when(federatorSupport).getFederationMember();
        btcReleaseClient.start(fed2);

        Mockito.verify(ethereum, Mockito.times(1)).addListener(ArgumentMatchers.any(EthereumListener.class));

        btcReleaseClient.stop(fed1);
        Mockito.verify(ethereum, never()).removeListener(ArgumentMatchers.any(EthereumListener.class));
    }

    @Test
    void if_stop_called_with_federations_rsk_blockchain_is_not_listened() {
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        Ethereum ethereum = mock(Ethereum.class);

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        // keys generated with indexes from 0 to 4
        int fed1MembersCount = 5;
        List<BtcECKey> fed1Keys = new ArrayList<>();
        for (int i = 0; i < fed1MembersCount; i++) {
            String seed = "seed" + i;
            BtcECKey key = getBtcEcKeyFromSeed(seed);
            fed1Keys.add(key);
        }
        Federation fed1 = TestUtils.createStandardMultisigFederation(params, fed1Keys);
        FederationMember federationMember1 = fed1.getMembers().get(0);
        doReturn(federationMember1).when(federatorSupport).getFederationMember();
        btcReleaseClient.start(fed1);

        // keys generated with indexes from 1 to 5, making sure both feds have one member just part of them
        int fed2MembersCount = 5;
        List<BtcECKey> fed2Keys = new ArrayList<>();
        for (int i = 1; i < fed2MembersCount + 1; i++) {
            String seed = "seed" + i;
            BtcECKey key = getBtcEcKeyFromSeed(seed);
            fed2Keys.add(key);
        }
        Federation fed2 = TestUtils.createStandardMultisigFederation(params, fed2Keys);
        FederationMember federationMember2 = fed2.getMembers().get(0);
        doReturn(federationMember2).when(federatorSupport).getFederationMember();
        btcReleaseClient.start(fed2);

        Mockito.verify(ethereum, Mockito.times(1)).addListener(ArgumentMatchers.any(EthereumListener.class));

        btcReleaseClient.stop(fed1);
        btcReleaseClient.stop(fed2);
        Mockito.verify(ethereum, Mockito.times(1)).removeListener(ArgumentMatchers.any(EthereumListener.class));
    }


    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @Tag("process releases")
    class ProcessReleasesTests {
        // when recreating already signed pegouts
        // we need to manually add the sigs,
        // since the real signing is done by the bridge

        private static final byte[] BRIDGE_ADDRESS = PrecompiledContracts.BRIDGE_ADDR.getBytes();
        private static final CallTransaction.Function RELEASE_REQUESTED_EVENT = BridgeEvents.RELEASE_REQUESTED.getEvent();
        private static final CallTransaction.Function PEGOUT_TRANSACTION_CREATED_EVENT = BridgeEvents.PEGOUT_TRANSACTION_CREATED.getEvent();
        private static final byte[] WRONG_TOPIC = TestUtils.createHash(456).getBytes();

        // feds setup
        private static final ECKey.ECDSASignature INVALID_ETH_SIG_1 = new ECKey.ECDSASignature(
            BigInteger.ONE,
            BigInteger.TEN
        );
        private static final int LATEST_HSM_VERSION = TestUtils.getLatestHsmVersion().getNumber();
        private static final int KEY_FILE_VERSION = 1;
        private static final String HSM_BTC_KEY_ID = "m/44'/0'/0'/0/0";
        private static final BigInteger NO_FAULT = BigInteger.ZERO;
        private static final BigInteger S_FAULT = BigInteger.ONE;
        private static final Byte RECOVERY_ID = 27;

        private final BtcECKey keyFile1BtcPubKey = getBtcEcKeyFromSeed("keyFile1BtcPubKey");
        private final ECKey keyFile1RskPubKey = ECKey.fromPublicOnly(keyFile1BtcPubKey.getPubKey());
        private final BtcECKey keyFile2BtcPubKey = getBtcEcKeyFromSeed("keyFile2BtcPubKey");
        private final ECKey keyFile2RskPubKey = ECKey.fromPublicOnly(keyFile2BtcPubKey.getPubKey());
        private final BtcECKey hsm1BtcPubKey = getBtcEcKeyFromSeed("hsm1BtcPubKey");
        private final ECKey hsm1RskPubKey = getEcKeyFromSeed("hsm1RskPubKey");
        private final BtcECKey hsm2BtcPubKey = getBtcEcKeyFromSeed("hsm2BtcPubKey");
        private final ECKey hsm2RskPubKey = getEcKeyFromSeed("hsm2RskPubKey");
        private final FederationMember keyFile1Member = new FederationMember(keyFile1BtcPubKey, keyFile1RskPubKey, keyFile1RskPubKey);
        private final FederationMember keyFile2Member = new FederationMember(keyFile2BtcPubKey, keyFile2RskPubKey, keyFile2RskPubKey);
        private final FederationMember hsm1Member = new FederationMember(hsm1BtcPubKey, hsm1RskPubKey, hsm1RskPubKey);
        private final FederationMember hsm2Member = new FederationMember(hsm2BtcPubKey, hsm2RskPubKey, hsm2RskPubKey);
        private final List<FederationMember> members = List.of(keyFile1Member, keyFile2Member, hsm1Member, hsm2Member);
        private final FederationConstants federationMainnetConstants = FederationMainNetConstants.getInstance();
        private final long erpActivationDelay = federationMainnetConstants.getErpFedActivationDelay();
        private final Instant creationTime = Instant.ofEpochSecond(100_000_000L);
        private final long creationBlockNumber = 1L;

        private final FederationArgs federationArgs = new FederationArgs(members, creationTime, creationBlockNumber, params);
        private final Federation segwitFederation =
            FederationFactory.buildP2shP2wshErpFederation(federationArgs, erpFedKeys, erpActivationDelay);

        private final Keccak256 unprocessableTestnetPegoutRskTxCreationHash = new Keccak256("86c6739feeb9279d8c7cd85bc6732cb818c3a9d54b55a070adfe1d31ba10f4e5");
        private final Keccak256 releaseCreationRskTxHash = new Keccak256("0102030405060708090000000000000000000000000000000000000000000000");
        private final byte[] releaseCreationRskTxHashBytes = releaseCreationRskTxHash.getBytes();

        private final Keccak256 anotherRskTxHash = createHash(123);

        private final RskAddress pegnatoryAddress = new RskAddress(TestUtils.getEcKeyFromSeed("pegnatory").getAddress());
        private final LogInfo updateCollectionsLog = createUpdateCollectionsLog(pegnatoryAddress);

        private final Coin pegoutAmount = Coin.COIN;
        private final byte[] releaseRequestedEventData = buildEncodedData(RELEASE_REQUESTED_EVENT, pegoutAmount.getValue());

        private final Coin prevReleaseTxValue = Coin.COIN;
        private final byte[] serializedOutpointValues = UtxoUtils.encodeOutpointValues(List.of(prevReleaseTxValue));
        private final byte[] pegoutTransactionCreatedEventData = buildEncodedData(PEGOUT_TRANSACTION_CREATED_EVENT, serializedOutpointValues);

        private BtcTransaction releaseTx;
        private byte[] releaseBtcTxHashBytes;
        private SortedMap<Keccak256, BtcTransaction> releases;
        private SignerMessageBuilderFactory signerMessageBuilderFactory;
        private ReleaseCreationInformationGetter releaseCreationInformationGetter;
        private ReleaseRequirementsEnforcer releaseRequirementsEnforcer;
        private List<Transaction> rskTxsList;

        @BeforeEach
        void setUp() {
            powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
            releases = new TreeMap<>();

            rskTxsList = new ArrayList<>();
            when(bestBlock.getTransactionsList()).thenReturn(rskTxsList);

            releaseCreationInformationGetter = new ReleaseCreationInformationGetter(receiptStore, blockStore);
            signerMessageBuilderFactory = new SignerMessageBuilderFactory(receiptStore);
            releaseRequirementsEnforcer = mock(ReleaseRequirementsEnforcer.class);
        }

        void testnetPowpegNodeSetUp() {
            constants = Constants.testnet(mock(ActivationConfig.class));
            powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        }

        private void setUpReleaseTxFromFed(Federation federation) {
            buildReleaseTx(federation);
            setUpBlockchainForProcessingRelease(releaseCreationRskTxHash, releaseTx);
        }

        private void buildReleaseTx(Federation federation) {
            // set up for release tx
            BtcTransaction prevTx = new BtcTransaction(params);
            prevTx.addOutput(prevReleaseTxValue, federation.getAddress());
            releaseTx = new BtcTransaction(params);
            releaseTx.addInput(prevTx.getOutput(0));
            addSpendingFederationBaseScript(
                releaseTx,
                0,
                federation.getRedeemScript(),
                federation.getFormatVersion()
            );

            releaseBtcTxHashBytes = releaseTx.getHash().getBytes();
        }

        private void setUpBlockchainForProcessingRelease(Keccak256 releaseCreationRskTxHash, BtcTransaction releaseTx) {
            addReleaseTxToSet(releaseCreationRskTxHash, releaseTx);

            TransactionReceipt rskTxReceipt = buildTxReceiptForRskTx(releaseCreationRskTxHash);
            addNeededLogsForSigning(rskTxReceipt, releaseCreationRskTxHash, releaseTx);
            setUpBlockChain(rskTxReceipt, releaseCreationRskTxHash);
        }

        private void addReleaseTxToSet(Keccak256 releaseCreationRskTxHash, BtcTransaction releaseTx) {
            // put release in set
            releases.put(releaseCreationRskTxHash, releaseTx);
            // add rsk tx to txs list
            Transaction rskTx = mock(Transaction.class);
            when(rskTx.getHash()).thenReturn(releaseCreationRskTxHash);
            rskTxsList.add(rskTx);
        }

        private void addNeededLogsForSigning(TransactionReceipt rskTxReceipt, Keccak256 releaseCreationRskTxHash, BtcTransaction releaseTx) {
            addLogToRskTxReceipt(rskTxReceipt, updateCollectionsLog);
            addValidReleaseRequestedLogs(rskTxReceipt, releaseCreationRskTxHash, releaseTx);
            addValidPegoutTransactionCreatedEventLogs(rskTxReceipt, releaseTx);
        }

        private void addValidReleaseRequestedLogs(TransactionReceipt rskTxReceipt, Keccak256 releaseCreationRskTxHash, BtcTransaction releaseTx) {
            Sha256Hash originalReleaseTxHash = releaseTx.getHash();
            Coin prevTxValue = releaseTx.getInput(0).getValue();
            LogInfo releaseRequestedLog = createReleaseRequestedLog(releaseCreationRskTxHash, originalReleaseTxHash, prevTxValue);
            addLogToRskTxReceipt(rskTxReceipt, releaseRequestedLog);
        }

        private void addValidPegoutTransactionCreatedEventLogs(TransactionReceipt rskTxReceipt, BtcTransaction releaseTx) {
            Sha256Hash originalReleaseTxHash = releaseTx.getHash();
            List<Coin> outpointValues = releaseTx.getInputs().stream().map(TransactionInput::getValue).toList();
            byte[] serializedOutpointValues = UtxoUtils.encodeOutpointValues(outpointValues);
            LogInfo pegoutTransactionCreatedLog = createPegoutTransactionCreatedLog(originalReleaseTxHash, serializedOutpointValues);
            addLogToRskTxReceipt(rskTxReceipt, pegoutTransactionCreatedLog);
        }

        private void setUpBlockChain(TransactionReceipt txReceipt, Keccak256 releaseCreationRskTxHash) {
            int txIndex = releases.size(); // to not override txs
            TransactionInfo txInfo = buildTxInfo(txReceipt, rskBlockHash, txIndex);

            byte[] releaseCreationRskTxHashSerialized = releaseCreationRskTxHash.getBytes();
            byte[] rskBlockHashSerialized = rskBlockHash.getBytes();
            when(receiptStore.getInMainChain(releaseCreationRskTxHashSerialized, blockStore)).thenReturn(Optional.of(txInfo));
            when(receiptStore.get(releaseCreationRskTxHashSerialized, rskBlockHashSerialized)).thenReturn(Optional.of(txInfo));
            when(blockStore.getBlockByHash(rskBlockHashSerialized)).thenReturn(bestBlock);
        }

        @Test
        void processReleases_signWithKeyFile_segwitFed_whenSetHasUnprocessablePegout_testnet_shouldSkipJustIt() throws Exception {
            // Arrange
            testnetPowpegNodeSetUp();
            setUpReleaseTxFromFed(segwitFederation);
            BtcTransaction unprocessableReleaseTx = buildUnprocessableReleaseTx(segwitFederation);
            setUpBlockchainForProcessingRelease(unprocessableTestnetPegoutRskTxCreationHash, unprocessableReleaseTx);
            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, keyFile1BtcPubKey);
            setUpFederator(segwitFederation, keyFile1Member, KEY_FILE_VERSION, ethSig);

            // act
            for (int i = 0; i < releases.size(); i++) {
                client.processReleases(releases.entrySet());
            }

            // assert
            assertTxWasSigned(releaseCreationRskTxHash, ethSig);
            assertTxWasNotSigned(unprocessableTestnetPegoutRskTxCreationHash);
        }

        @Test
        void processReleases_signWithKeyFile_segwitFed_whenSetHasUnprocessablePegout_mainnet_shouldSignAllTxs() throws Exception {
            // Arrange
            setUpReleaseTxFromFed(segwitFederation);
            BtcTransaction unprocessableReleaseTx = buildUnprocessableReleaseTx(segwitFederation);
            setUpBlockchainForProcessingRelease(unprocessableTestnetPegoutRskTxCreationHash, unprocessableReleaseTx);
            Sha256Hash releaseTxSigHash = calculateInputSigHash(releaseTx, 0);
            ECKey.ECDSASignature releaseTxEthSig = createTxSignature(releaseTx, 0, keyFile1BtcPubKey);
            doReturn(releaseTxEthSig).when(signer).sign(
                eq(BTC.getKeyId()),
                argThat(message -> Arrays.equals(releaseTxSigHash.getBytes(), message.getBytes()))
            );
            Sha256Hash unprocessableReleaseTxSigHash = calculateInputSigHash(unprocessableReleaseTx, 0);
            ECKey.ECDSASignature unprocessableReleaseTxEthSig = createTxSignature(unprocessableReleaseTx, 0, keyFile1BtcPubKey);
            doReturn(unprocessableReleaseTxEthSig).when(signer).sign(
                eq(BTC.getKeyId()),
                argThat(message -> Arrays.equals(unprocessableReleaseTxSigHash.getBytes(), message.getBytes()))
            );
            when(signer.getPublicKey(BTC.getKeyId())).thenReturn(new ECPublicKey(keyFile1BtcPubKey.getPubKey()));
            when(signer.getVersionForKeyId(BTC.getKeyId())).thenReturn(KEY_FILE_VERSION);
            setUpNewClient(segwitFederation, keyFile1Member);

            // act
            for (int i = 0; i < releases.size(); i++) {
                client.processReleases(releases.entrySet());
            }

            // assert
            assertTxWasSigned(releaseCreationRskTxHash, releaseTxEthSig);
            assertTxWasSigned(unprocessableTestnetPegoutRskTxCreationHash, unprocessableReleaseTxEthSig);
        }

        @Test
        void processReleases_signWithHSM_segwitFed_whenSetHasUnprocessablePegout_testnet_shouldSkipJustIt() throws Exception {
            // Arrange
            testnetPowpegNodeSetUp();
            setUpReleaseTxFromFed(segwitFederation);
            BtcTransaction unprocessableReleaseTx = buildUnprocessableReleaseTx(segwitFederation);
            setUpBlockchainForProcessingRelease(unprocessableTestnetPegoutRskTxCreationHash, unprocessableReleaseTx);
            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            for (int i = 0; i < releases.size(); i++) {
                client.processReleases(releases.entrySet());
            }

            // assert
            assertTxWasSigned(releaseCreationRskTxHash, ethSig);
            assertTxWasNotSigned(unprocessableTestnetPegoutRskTxCreationHash);
        }

        @Test
        void processReleases_signWithHSM_segwitFed_whenSetHasUnprocessablePegout_mainnet_shouldSignAllTxs() throws Exception {
            // Arrange
            setUpReleaseTxFromFed(segwitFederation);
            BtcTransaction unprocessableReleaseTx = buildUnprocessableReleaseTx(segwitFederation);
            setUpBlockchainForProcessingRelease(unprocessableTestnetPegoutRskTxCreationHash, unprocessableReleaseTx);
            Sha256Hash releaseTxSigHash = calculateInputSigHash(releaseTx, 0);
            ECKey.ECDSASignature releaseTxEthSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            doReturn(releaseTxEthSig).when(signer).sign(
                eq(BTC.getKeyId()),
                argThat(message -> Arrays.equals(releaseTxSigHash.getBytes(), message.getBytes()))
            );
            Sha256Hash unprocessableReleaseTxSigHash = calculateInputSigHash(unprocessableReleaseTx, 0);
            ECKey.ECDSASignature unprocessableReleaseTxEthSig = createTxSignature(unprocessableReleaseTx, 0, hsm1BtcPubKey);
            doReturn(unprocessableReleaseTxEthSig).when(signer).sign(
                eq(BTC.getKeyId()),
                argThat(message -> Arrays.equals(unprocessableReleaseTxSigHash.getBytes(), message.getBytes()))
            );
            when(signer.getPublicKey(BTC.getKeyId())).thenReturn(new ECPublicKey(hsm1BtcPubKey.getPubKey()));
            when(signer.getVersionForKeyId(BTC.getKeyId())).thenReturn(LATEST_HSM_VERSION);
            setUpNewClient(segwitFederation, hsm1Member);

            // act
            for (int i = 0; i < releases.size(); i++) {
                client.processReleases(releases.entrySet());
            }

            // assert
            assertTxWasSigned(releaseCreationRskTxHash, releaseTxEthSig);
            assertTxWasSigned(unprocessableTestnetPegoutRskTxCreationHash, unprocessableReleaseTxEthSig);
        }

        @Test
        void processReleases_signWithKeyFile_segwitFed_ok() throws Exception {
            // Arrange
            setUpReleaseTxFromFed(segwitFederation);
            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, keyFile1BtcPubKey);
            setUpFederator(segwitFederation, keyFile1Member, KEY_FILE_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasSigned(releaseCreationRskTxHash, ethSig);
        }

        @Test
        void processReleases_signWithHSM_segwitFed_ok() throws Exception {
            // Arrange
            setUpReleaseTxFromFed(segwitFederation);
            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasSigned(releaseCreationRskTxHash, ethSig);
        }

        @Test
        void processReleases_signWithKeyFile_segwitFed_whenSameFederatorAlreadySigned_shouldNotSignAgain() throws Exception {
            // Arrange
            setUpReleaseTxFromFed(segwitFederation);
            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, keyFile1BtcPubKey);
            setUpFederator(segwitFederation, keyFile1Member, KEY_FILE_VERSION, ethSig);
            TestUtils.addSignatures(releaseTx, keyFile1BtcPubKey);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_signWithHSM_segwitFed_whenSameFederatorAlreadySigned_shouldNotSignAgain() throws Exception {
            // Arrange
            setUpReleaseTxFromFed(segwitFederation);
            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);
            TestUtils.addSignatures(releaseTx, hsm1BtcPubKey);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_signWithKeyFile_whenOtherFedAlreadySigned_segwitFed_ok() throws Exception {
            // arrange
            setUpReleaseTxFromFed(segwitFederation);
            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, keyFile1BtcPubKey);
            setUpFederator(segwitFederation, keyFile1Member, KEY_FILE_VERSION, ethSig);
            TestUtils.addSignatures(releaseTx, hsm1BtcPubKey);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasSigned(releaseCreationRskTxHash, ethSig);
        }

        @Test
        void processReleases_signWithHSM_whenOtherFedAlreadySigned_segwitFed_ok() throws Exception {
            // Arrange
            setUpReleaseTxFromFed(segwitFederation);
            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);
            TestUtils.addSignatures(releaseTx, keyFile1BtcPubKey);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasSigned(releaseCreationRskTxHash, ethSig);
        }

        @Test
        void processReleases_whenTxHasEmptyReceipt_shouldNotSign() throws Exception {
            // arrange
            buildReleaseTx(segwitFederation);
            addReleaseTxToSet(releaseCreationRskTxHash, releaseTx);
            // replace tx receipt to not have logs
            TransactionReceipt txReceipt = buildTxReceiptForRskTx(releaseCreationRskTxHash);
            txReceipt.setLogInfoList(Collections.emptyList());
            setUpBlockChain(txReceipt, releaseCreationRskTxHash);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_whenBlockDoesNotContainPegoutCreationRskTx_shouldNotSign() throws Exception {
            // arrange
            // put release in set
            buildReleaseTx(segwitFederation);
            releases.put(releaseCreationRskTxHash, releaseTx);

            // block will not contain pegoutCreationRskTx, but another one
            Transaction anotherRskTx = mock(Transaction.class);
            when(anotherRskTx.getHash()).thenReturn(anotherRskTxHash);
            rskTxsList.clear();
            rskTxsList.add(anotherRskTx);
            // tx receipt for the other tx
            TransactionReceipt txReceipt = buildTxReceiptForRskTx(anotherRskTxHash);
            txReceipt.setLogInfoList(Collections.emptyList());
            setUpBlockChain(txReceipt, anotherRskTxHash);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            verify(federatorSupport, never()).addSignature(anyList(), any(byte[].class));
        }

        @Test
        void processReleases_whenReleaseRequestedLogIsFromWrongSender_shouldNotSign() throws Exception {
            // arrange
            // build wrong log - correct topics but from another sender (not the bridge)
            buildReleaseTx(segwitFederation);
            List<DataWord> topics = buildEncodedTopics(
                RELEASE_REQUESTED_EVENT,
                releaseCreationRskTxHashBytes,
                releaseBtcTxHashBytes
            );
            byte[] sender = org.bouncycastle.util.encoders.Hex.decode("deadbeefdeadbeefdeadbeefdeadbeefdeadbeef");
            LogInfo wrongLog = buildLogInfoFrom(sender, topics, releaseRequestedEventData);
            setUpReleaseTxWithWrongReleaseRequestedLog(wrongLog);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_whenReleaseRequestedLogHasWrongReleaseRequestedTopic_shouldNotSign() throws Exception {
            // arrange
            // build wrong log - wrong event topic
            buildReleaseTx(segwitFederation);
            CallTransaction.Function wrongEvent = BridgeEvents.LOCK_BTC.getEvent();
            List<DataWord> topics = buildCustomTopics(
                wrongEvent,
                List.of(releaseCreationRskTxHashBytes, releaseBtcTxHashBytes)
            );
            LogInfo wrongLog = buildLogInfoFrom(BRIDGE_ADDRESS, topics, releaseRequestedEventData);
            setUpReleaseTxWithWrongReleaseRequestedLog(wrongLog);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_whenReleaseRequestedLogHasWrongPegoutCreationRskTxHashTopic_shouldNotSign() throws Exception {
            // arrange
            // build wrong log - wrong pegoutCreationRskTxHash topic
            buildReleaseTx(segwitFederation);
            List<DataWord> topics = buildCustomTopics(
                RELEASE_REQUESTED_EVENT,
                List.of(WRONG_TOPIC, releaseBtcTxHashBytes)
            );
            LogInfo wrongLog = buildLogInfoFrom(BRIDGE_ADDRESS, topics, releaseRequestedEventData);
            setUpReleaseTxWithWrongReleaseRequestedLog(wrongLog);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_whenReleaseRequestedLogHasWrongPegoutBtcTxHashTopic_shouldNotSign() throws Exception {
            // arrange
            // build wrong log - wrong pegoutBtcTxHash topic
            buildReleaseTx(segwitFederation);
            List<DataWord> topics = buildCustomTopics(
                RELEASE_REQUESTED_EVENT,
                List.of(releaseCreationRskTxHashBytes, WRONG_TOPIC)
            );
            LogInfo wrongLog = buildLogInfoFrom(BRIDGE_ADDRESS, topics, releaseRequestedEventData);
            setUpReleaseTxWithWrongReleaseRequestedLog(wrongLog);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_whenReleaseRequestedLogMissesPegoutCreationRskTxHashTopic_shouldNotSign() throws Exception {
            // arrange
            // build wrong log - missing pegoutCreationRskTxHash topic
            buildReleaseTx(segwitFederation);
            List<DataWord> topics = buildCustomTopics(RELEASE_REQUESTED_EVENT, List.of(releaseBtcTxHashBytes));
            LogInfo wrongLog = buildLogInfoFrom(BRIDGE_ADDRESS, topics, releaseRequestedEventData);
            setUpReleaseTxWithWrongReleaseRequestedLog(wrongLog);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_whenReleaseRequestedLogMissesPegoutBtcTxHashTopic_shouldNotSign() throws Exception {
            // arrange
            // build wrong log - missing pegoutBtcTxHash topic
            buildReleaseTx(segwitFederation);
            List<DataWord> topics = buildCustomTopics(RELEASE_REQUESTED_EVENT, List.of(releaseCreationRskTxHashBytes));
            LogInfo wrongLog = buildLogInfoFrom(BRIDGE_ADDRESS, topics, releaseRequestedEventData);
            setUpReleaseTxWithWrongReleaseRequestedLog(wrongLog);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_whenReleaseRequestedLogHasExtraTopics_shouldNotSign() throws Exception {
            // arrange
            // build wrong log - one extra topic
            buildReleaseTx(segwitFederation);
            List<DataWord> topics = buildCustomTopics(
                RELEASE_REQUESTED_EVENT,
                List.of(releaseCreationRskTxHashBytes, releaseBtcTxHashBytes, WRONG_TOPIC)
            );
            LogInfo wrongLog = buildLogInfoFrom(BRIDGE_ADDRESS, topics, releaseRequestedEventData);
            setUpReleaseTxWithWrongReleaseRequestedLog(wrongLog);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_whenAnotherTxHasExpectedLogs_shouldNotSign() throws BtcReleaseClientException, SignerException {
            // arrange
            // build release tx and add it to the set
            buildReleaseTx(segwitFederation);
            addReleaseTxToSet(releaseCreationRskTxHash, releaseTx);
            // but put the logs in another rsk tx
            TransactionReceipt anotherRskTxReceipt = buildTxReceiptForRskTx(anotherRskTxHash);
            addNeededLogsForSigning(anotherRskTxReceipt, releaseCreationRskTxHash, releaseTx);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            verify(federatorSupport, never()).addSignature(anyList(), any(byte[].class));
        }

        private void setUpReleaseTxWithWrongReleaseRequestedLog(LogInfo wrongLog) {
            addReleaseTxToSet(releaseCreationRskTxHash, releaseTx);

            TransactionReceipt rskTxReceipt = buildTxReceiptForRskTx(releaseCreationRskTxHash);

            addLogToRskTxReceipt(rskTxReceipt, wrongLog);
            addValidPegoutTransactionCreatedEventLogs(rskTxReceipt, releaseTx);

            setUpBlockChain(rskTxReceipt, releaseCreationRskTxHash);
        }

        @Test
        void processReleases_whenPegoutTransactionCreatedLogFromWrongSender_shouldNotSign() throws Exception {
            // arrange
            // build wrong log - correct topics but from another sender (not the bridge)
            buildReleaseTx(segwitFederation);
            List<DataWord> topics = buildCustomTopics(
                PEGOUT_TRANSACTION_CREATED_EVENT,
                List.of(releaseBtcTxHashBytes)
            );
            byte[] sender = org.bouncycastle.util.encoders.Hex.decode("deadbeefdeadbeefdeadbeefdeadbeefdeadbeef");
            LogInfo wrongPegoutLog = buildLogInfoFrom(sender, topics, pegoutTransactionCreatedEventData);
            setUpReleaseTxWithWrongPegoutTransactionCreatedLog(wrongPegoutLog);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_whenPegoutTransactionCreatedLogHasWrongEventTopic_shouldNotSign() throws Exception {
            // arrange
            // build wrong log - wrong event topic
            buildReleaseTx(segwitFederation);
            CallTransaction.Function wrongEvent = BridgeEvents.LOCK_BTC.getEvent();
            List<DataWord> topics = buildCustomTopics(wrongEvent, List.of(releaseBtcTxHashBytes));
            LogInfo wrongPegoutLog = buildLogInfoFrom(BRIDGE_ADDRESS, topics, pegoutTransactionCreatedEventData);
            setUpReleaseTxWithWrongPegoutTransactionCreatedLog(wrongPegoutLog);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_whenPegoutTransactionCreatedLogHasWrongPegoutBtcTxHashTopic_shouldNotSign() throws Exception {
            // arrange
            // build wrong log - wrong pegoutBtcTxHash topic
            buildReleaseTx(segwitFederation);
            List<DataWord> topics = buildCustomTopics(
                PEGOUT_TRANSACTION_CREATED_EVENT,
                List.of(WRONG_TOPIC)
            );
            LogInfo wrongPegoutLog = buildLogInfoFrom(BRIDGE_ADDRESS, topics, pegoutTransactionCreatedEventData);
            setUpReleaseTxWithWrongPegoutTransactionCreatedLog(wrongPegoutLog);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_whenPegoutTransactionCreatedLogMissesPegoutBtcTxHashTopic_shouldNotSign() throws Exception {
            // arrange
            // build wrong log - missing pegoutBtcTxHash topic
            buildReleaseTx(segwitFederation);
            List<DataWord> topics = buildCustomTopics(PEGOUT_TRANSACTION_CREATED_EVENT, List.of());
            LogInfo wrongPegoutLog = buildLogInfoFrom(BRIDGE_ADDRESS, topics, pegoutTransactionCreatedEventData);
            setUpReleaseTxWithWrongPegoutTransactionCreatedLog(wrongPegoutLog);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_whenPegoutTransactionCreatedLogHasExtraTopics_shouldNotSign() throws Exception {
            // arrange
            // build wrong log - one extra topic
            buildReleaseTx(segwitFederation);
            List<DataWord> topics = buildCustomTopics(
                PEGOUT_TRANSACTION_CREATED_EVENT,
                List.of(releaseBtcTxHashBytes, WRONG_TOPIC)
            );
            LogInfo wrongPegoutLog = buildLogInfoFrom(BRIDGE_ADDRESS, topics, pegoutTransactionCreatedEventData);
            setUpReleaseTxWithWrongPegoutTransactionCreatedLog(wrongPegoutLog);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, ethSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_signWithHSM_withInvalidSignature_shouldNotSign() throws Exception {
            // Arrange
            // INVALID_ETH_SIG_1 is not a valid signature of the pegout sighash for hsm1 public key
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, INVALID_ETH_SIG_1);
            setUpReleaseTxFromFed(segwitFederation);

            // act & assert
            client.processReleases(releases.entrySet());
            assertTxWasNotSigned(releaseCreationRskTxHash);

            // pegout was not cached as signed, so it tries to sign it again on the next round
            clearInvocations(signer);
            client.processReleases(releases.entrySet());
            verify(signer).sign(eq(BTC.getKeyId()), any(SignerMessage.class));
        }

        @Test
        void processReleases_signWithHSM_withInvalidSignatureForSecondInput_shouldNotSign() throws Exception {
            // Arrange
            // build a release tx with two inputs
            List<Coin> outpointValues = List.of(Coin.COIN, Coin.COIN.div(2));
            BtcTransaction prevTx = new BtcTransaction(params);
            outpointValues.forEach(value -> prevTx.addOutput(value, segwitFederation.getAddress()));
            releaseTx = new BtcTransaction(params);
            for (int inputIndex = 0; inputIndex < outpointValues.size(); inputIndex++) {
                releaseTx.addInput(prevTx.getOutput(inputIndex));
                addSpendingFederationBaseScript(
                    releaseTx,
                    inputIndex,
                    segwitFederation.getRedeemScript(),
                    segwitFederation.getFormatVersion()
                );
            }
            setUpBlockchainForProcessingRelease(releaseCreationRskTxHash, releaseTx);

            // valid signature for the first input, invalid one for the second
            Sha256Hash firstInputSigHash = calculateInputSigHash(releaseTx, 0);
            ECKey.ECDSASignature firstInputEthSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            doReturn(firstInputEthSig).when(signer).sign(
                eq(BTC.getKeyId()),
                argThat(message -> Arrays.equals(firstInputSigHash.getBytes(), message.getBytes()))
            );
            Sha256Hash secondInputSigHash = calculateInputSigHash(releaseTx, 1);
            doReturn(INVALID_ETH_SIG_1).when(signer).sign(
                eq(BTC.getKeyId()),
                argThat(message -> Arrays.equals(secondInputSigHash.getBytes(), message.getBytes()))
            );
            when(signer.getPublicKey(BTC.getKeyId())).thenReturn(new ECPublicKey(hsm1BtcPubKey.getPubKey()));
            when(signer.getVersionForKeyId(BTC.getKeyId())).thenReturn(LATEST_HSM_VERSION);
            setUpNewClient(segwitFederation, hsm1Member);

            // act & assert
            client.processReleases(releases.entrySet());
            // both inputs were signed, but the signatures were not sent to the bridge
            verify(signer, times(2)).sign(eq(BTC.getKeyId()), any(SignerMessage.class));
            assertTxWasNotSigned(releaseCreationRskTxHash);

            // pegout was not cached as signed, so it tries to sign it again on the next round
            clearInvocations(signer);
            client.processReleases(releases.entrySet());
            verify(signer, times(2)).sign(eq(BTC.getKeyId()), any(SignerMessage.class));
        }

        @Test
        void processReleases_signWithHSM_whenInvalidSignatureForOneRound_shouldSignOnNextRound() throws Exception {
            // Arrange
            setUpReleaseTxFromFed(segwitFederation);
            when(signer.getPublicKey(BTC.getKeyId())).thenReturn(new ECPublicKey(hsm1BtcPubKey.getPubKey()));
            when(signer.getVersionForKeyId(BTC.getKeyId())).thenReturn(LATEST_HSM_VERSION);
            setUpNewClient(segwitFederation, hsm1Member);

            // act & assert
            // first round returns an invalid signature, next round a valid one
            when(signer.sign(eq(BTC.getKeyId()), any(SignerMessage.class))).thenReturn(INVALID_ETH_SIG_1);
            client.processReleases(releases.entrySet());
            assertTxWasNotSigned(releaseCreationRskTxHash);

            ECKey.ECDSASignature ethSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            when(signer.sign(eq(BTC.getKeyId()), any(SignerMessage.class))).thenReturn(ethSig);
            client.processReleases(releases.entrySet());
            assertTxWasSigned(releaseCreationRskTxHash, ethSig);

            // pegout was cached as signed, so it is not signed again
            clearInvocations(signer);
            client.processReleases(releases.entrySet());
            verify(signer, never()).sign(any(KeyId.class), any(SignerMessage.class));
        }

        @Test
        void processReleases_signWithHSM_withValidSignatureFromAnotherKey_shouldNotSign() throws Exception {
            // Arrange
            setUpReleaseTxFromFed(segwitFederation);
            // valid signature of the pegout sighash, but made with a key that is not the federator's
            ECKey.ECDSASignature anotherKeyEthSig = createTxSignature(releaseTx, 0, hsm2BtcPubKey);
            setUpFederator(segwitFederation, hsm1Member, LATEST_HSM_VERSION, anotherKeyEthSig);

            // act
            client.processReleases(releases.entrySet());

            // assert
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_signWithHSMSigner_whenHSMReturnsValidSignature_shouldSign() throws Exception {
            // Arrange
            setUpReleaseTxFromFed(segwitFederation);
            setUpHSMSigner(hsm1BtcPubKey, NO_FAULT, null);
            setUpNewClient(segwitFederation, hsm1Member);

            // act
            client.processReleases(releases.entrySet());

            // assert
            ECKey.ECDSASignature expectedEthSig = createTxSignature(releaseTx, 0, hsm1BtcPubKey);
            assertTxWasSigned(releaseCreationRskTxHash, expectedEthSig);
        }

        @Test
        void processReleases_signWithHSMSigner_whenHSMReturnsFaultySignature_shouldNotSign() throws Exception {
            // Arrange
            setUpReleaseTxFromFed(segwitFederation);
            setUpHSMSigner(hsm1BtcPubKey, S_FAULT, null);
            setUpNewClient(segwitFederation, hsm1Member);

            // act
            client.processReleases(releases.entrySet());

            // assert
            verify(hsmClient).sign(eq(HSM_BTC_KEY_ID), any(SignerMessage.class));
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_signWithHSMSigner_whenHSMReturnsFaultySignatureWithRecoveryId_shouldNotSign() throws Exception {
            // Arrange
            // with a recovery id, HSMSignature skips the public key recovery,
            // so the signature check in BtcReleaseClient is the only protection
            setUpReleaseTxFromFed(segwitFederation);
            setUpHSMSigner(hsm1BtcPubKey, S_FAULT, RECOVERY_ID);
            setUpNewClient(segwitFederation, hsm1Member);

            // act
            client.processReleases(releases.entrySet());

            // assert
            verify(hsmClient).sign(eq(HSM_BTC_KEY_ID), any(SignerMessage.class));
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        @Test
        void processReleases_signWithHSM_whenHsmIsUpdatingItsState_shouldNotSign() throws Exception {
            // Arrange
            setUpReleaseTxFromFed(segwitFederation);

            HSMBookkeepingClient hsmBookkeepingClient = mock(HSMBookkeepingClient.class);
            PowHSMState powHSMState = new PowHSMState(rskBlockHash.toHexString(), rskBlockHash.toHexString(), true);
            when(hsmBookkeepingClient.getPowHSMState()).thenReturn(powHSMState);

            releaseRequirementsEnforcer = new ReleaseRequirementsEnforcer(blockStore, hsmBookkeepingClient);
            setUpHSMSigner(hsm1BtcPubKey, NO_FAULT, null);
            setUpNewClient(segwitFederation, hsm1Member);

            // act
            client.processReleases(releases.entrySet());

            // assert
            verify(hsmClient, never()).sign(eq(HSM_BTC_KEY_ID), any(SignerMessage.class));
            assertTxWasNotSigned(releaseCreationRskTxHash);
        }

        /**
         * Replaces the mocked signer with a real ECDSAHSMSigner backed by a mocked HSM client.
         * The client signs the message with the given key and adds sFault to s, to simulate a device glitch.
         */
        private void setUpHSMSigner(BtcECKey hsmKey, BigInteger sFault, Byte recoveryId) throws HSMClientException {
            when(hsmClient.getVersion()).thenReturn(TestUtils.getLatestHsmVersion());
            when(hsmClient.getPublicKey(HSM_BTC_KEY_ID)).thenReturn(hsmKey.getPubKey());
            when(hsmClient.sign(eq(HSM_BTC_KEY_ID), any(SignerMessage.class))).thenAnswer(invocation -> {
                SignerMessage message = invocation.getArgument(1);
                BtcECKey.ECDSASignature sig = hsmKey.sign(Sha256Hash.wrap(message.getBytes()));
                byte[] r = ByteUtil.bigIntegerToBytes(sig.r, 32);
                byte[] s = ByteUtil.bigIntegerToBytes(sig.s.add(sFault), 32);
                return new HSMSignature(r, s, message.getBytes(), hsmKey.getPubKey(), recoveryId);
            });

            HSMSigningClientProvider clientProvider = mock(HSMSigningClientProvider.class);
            when(clientProvider.getSigningClient()).thenReturn(hsmClient);
            ECDSAHSMSigner hsmSigner = new ECDSAHSMSigner(clientProvider);
            hsmSigner.addKeyMapping(BTC.getKeyId(), HSM_BTC_KEY_ID);
            signer = hsmSigner;
        }

        private BtcTransaction buildUnprocessableReleaseTx(Federation federation) {
            BtcTransaction prevTx = new BtcTransaction(params);
            Coin prevTxValue = Coin.COIN.div(2);
            prevTx.addOutput(prevTxValue, federation.getAddress());
            BtcTransaction unprocessableReleaseTx = new BtcTransaction(params);
            unprocessableReleaseTx.addInput(prevTx.getOutput(0));

            addSpendingFederationBaseScript(
                unprocessableReleaseTx,
                0,
                federation.getRedeemScript(),
                federation.getFormatVersion()
            );

            return unprocessableReleaseTx;
        }

        private void setUpReleaseTxWithWrongPegoutTransactionCreatedLog(LogInfo wrongLog) {
            addReleaseTxToSet(releaseCreationRskTxHash, releaseTx);

            TransactionReceipt rskTxReceipt = buildTxReceiptForRskTx(releaseCreationRskTxHash);

            addValidReleaseRequestedLogs(rskTxReceipt, releaseCreationRskTxHash, releaseTx);
            addLogToRskTxReceipt(rskTxReceipt, wrongLog);

            setUpBlockChain(rskTxReceipt, releaseCreationRskTxHash);
        }

        private void setUpFederator(
            Federation federation,
            FederationMember member,
            int signerVersion,
            ECKey.ECDSASignature ethSig
        ) throws SignerException, BtcReleaseClientException {
            setUpSigner(member.getBtcPublicKey(), signerVersion, ethSig);
            setUpNewClient(federation, member);
        }

        private void setUpSigner(BtcECKey btcPubKey, int signerVersion, ECKey.ECDSASignature ethSig) throws SignerException {
            ECPublicKey signingKey = new ECPublicKey(btcPubKey.getPubKey());
            when(signer.getPublicKey(BTC.getKeyId())).thenReturn(signingKey);
            when(signer.getVersionForKeyId(BTC.getKeyId())).thenReturn(signerVersion);
            when(signer.sign(eq(BTC.getKeyId()), ArgumentMatchers.any())).thenReturn(ethSig);
        }

        private void setUpNewClient(Federation federation, FederationMember member) throws BtcReleaseClientException {
            doReturn(member).when(federatorSupport).getFederationMember();

            client = new BtcReleaseClient(
                mock(Ethereum.class),
                federatorSupport,
                powpegNodeSystemProperties,
                mock(NodeBlockProcessor.class)
            );
            client.setup(
                signer,
                signerMessageBuilderFactory,
                releaseCreationInformationGetter,
                releaseRequirementsEnforcer
            );

            client.start(federation);
        }

        private void assertTxWasSigned(Keccak256 rskTxHash, ECKey.ECDSASignature ethSig) {
            BtcECKey.ECDSASignature btcSig = new BtcECKey.ECDSASignature(ethSig.r, ethSig.s);
            verify(federatorSupport).addSignature(
                argThat(signatures -> Arrays.equals(btcSig.encodeToDER(), signatures.get(0))),
                argThat(rskHash -> Arrays.equals(rskTxHash.getBytes(), rskHash))
            );
        }

        private void assertTxWasNotSigned(Keccak256 rskTxHash) {
            verify(federatorSupport, never()).addSignature(
                anyList(),
                argThat(rskHash -> Arrays.equals(rskTxHash.getBytes(), rskHash))
            );
        }
    }

    @Test
    void having_two_pegouts_signs_only_one() throws Exception {
        // Arrange
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        List<BtcECKey> federationKeys = TestUtils.getFederationPrivateKeys(20);
        Federation federation = TestUtils.createP2shP2wshErpFederation(params, federationKeys);
        FederationMember federationMember = federation.getMembers().get(0);
        BtcTransaction tx1 = TestUtils.createBtcTransaction(params, federation);
        BtcTransaction tx2 = TestUtils.createBtcTransaction(params, federation);

        Keccak256 hash1 = createHash(0);
        Keccak256 hash2 = createHash(1);

        SortedMap<Keccak256, BtcTransaction> txs = new TreeMap<>();
        txs.put(hash1, tx1);
        txs.put(hash2, tx2);

        StateForFederator stateForFederator = new StateForFederator(txs);

        Ethereum ethereum = mock(Ethereum.class);
        AtomicReference<EthereumListener> ethereumListener = new AtomicReference<>();

        doAnswer((InvocationOnMock invocation) -> {
            ethereumListener.set((EthereumListener) invocation.getArguments()[0]);
            return null;
        }).when(ethereum).addListener(any(EthereumListener.class));

        doThrow(RuntimeException.class).when(federatorSupport).addSignature(
            anyList(),
            any(byte[].class)
        );
        doReturn(stateForFederator).when(federatorSupport).getStateForFederator();
        doReturn(federationMember).when(federatorSupport).getFederationMember();

        BtcECKey fedKey = new BtcECKey();
        ECPublicKey signerPublicKey = new ECPublicKey(fedKey.getPubKey());

        doReturn(signerPublicKey).when(signer).getPublicKey(BTC.getKeyId());
        doReturn(1).when(signer).getVersionForKeyId(ArgumentMatchers.any(KeyId.class));
        BtcECKey federatorPrivateKey = findPrivateKey(federationMember, federationKeys);
        setUpSignerForEveryInput(tx1, federatorPrivateKey);
        setUpSignerForEveryInput(tx2, federatorPrivateKey);

        SignerMessageBuilderFactory signerMessageBuilderFactory = new SignerMessageBuilderFactory(
            mock(ReceiptStore.class)
        );

        Keccak256 blockHash1 = createHash(2);
        Block block1 = mock(Block.class);
        TransactionReceipt txReceipt1 = mock(TransactionReceipt.class);
        TransactionInfo txInfo1 = mock(TransactionInfo.class);
        when(block1.getHash()).thenReturn(blockHash1);
        when(blockStore.getBlockByHash(blockHash1.getBytes())).thenReturn(block1);
        when(txInfo1.getReceipt()).thenReturn(txReceipt1);
        when(txInfo1.getBlockHash()).thenReturn(blockHash1.getBytes());
        Coin pegout1Amount = tx1.getOutputSum();
        when(txReceipt1.getLogInfoList()).thenReturn(List.of(
            createReleaseRequestedLog(hash1, tx1.getHash(), pegout1Amount),
            createPegoutTransactionCreatedLog(
                tx1.getHash(),
                UtxoUtils.encodeOutpointValues(Collections.singletonList(tx1.getInputSum()))
            )
        ));
        when(receiptStore.getInMainChain(hash1.getBytes(), blockStore)).thenReturn(Optional.of(txInfo1));

        Keccak256 blockHash2 = createHash(3);
        Block block2 = mock(Block.class);
        TransactionReceipt txReceipt2 = mock(TransactionReceipt.class);
        TransactionInfo txInfo2 = mock(TransactionInfo.class);
        when(block2.getHash()).thenReturn(blockHash2);
        when(blockStore.getBlockByHash(blockHash2.getBytes())).thenReturn(block2);
        when(txInfo2.getReceipt()).thenReturn(txReceipt2);
        when(txInfo2.getBlockHash()).thenReturn(blockHash2.getBytes());
        Coin pegout2Amount = tx2.getOutputSum();
        when(txReceipt2.getLogInfoList()).thenReturn(List.of(
            createReleaseRequestedLog(hash2, tx2.getHash(), pegout2Amount),
            createPegoutTransactionCreatedLog(
                tx2.getHash(),
                UtxoUtils.encodeOutpointValues(Collections.singletonList(tx2.getInputSum()))
            )
        ));
        when(receiptStore.getInMainChain(hash2.getBytes(), blockStore)).thenReturn(Optional.of(txInfo2));

        ReleaseCreationInformationGetter releaseCreationInformationGetter =
            new ReleaseCreationInformationGetter(
                receiptStore, blockStore
            );

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        btcReleaseClient.setup(
            signer,
            signerMessageBuilderFactory,
            releaseCreationInformationGetter,
            mock(ReleaseRequirementsEnforcer.class)
        );
        btcReleaseClient.start(federation);

        // Act
        ethereumListener.get().onBestBlock(bestBlock, Collections.emptyList());

        // Assert
        verify(federatorSupport, times(1)).addSignature(
            anyList(),
            any(byte[].class)
        );
    }

    @Test
    void onBestBlock_whenPegoutTxIsCached_shouldNotSignSamePegoutTxAgain() throws Exception {
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        List<BtcECKey> federationKeys = TestUtils.getFederationPrivateKeys(20);
        Federation federation = TestUtils.createP2shP2wshErpFederation(params, federationKeys);
        FederationMember federationMember = federation.getMembers().get(0);
        BtcTransaction pegout = TestUtils.createBtcTransaction(params, federation);
        Keccak256 pegoutCreationRskTxHash = createHash(0);
        SortedMap<Keccak256, BtcTransaction> rskTxsWaitingForSignatures = new TreeMap<>();
        rskTxsWaitingForSignatures.put(pegoutCreationRskTxHash, pegout);
        StateForFederator stateForFederator = new StateForFederator(rskTxsWaitingForSignatures);

        Ethereum ethereum = mock(Ethereum.class);
        AtomicReference<EthereumListener> ethereumListener = new AtomicReference<>();
        doAnswer((InvocationOnMock invocation) -> {
            ethereumListener.set((EthereumListener) invocation.getArguments()[0]);
            return null;
        }).when(ethereum).addListener(any(EthereumListener.class));

        doReturn(stateForFederator).when(federatorSupport).getStateForFederator();
        doReturn(federationMember).when(federatorSupport).getFederationMember();

        BtcECKey fedKey = new BtcECKey();
        ECPublicKey signerPublicKey = new ECPublicKey(fedKey.getPubKey());

        doReturn(signerPublicKey).when(signer).getPublicKey(BTC.getKeyId());
        doReturn(1).when(signer).getVersionForKeyId(ArgumentMatchers.any(KeyId.class));
        BtcECKey federatorPrivateKey = findPrivateKey(federationMember, federationKeys);
        doReturn(createTxSignature(pegout, 0, federatorPrivateKey)).when(signer).sign(any(KeyId.class), any(SignerMessage.class));

        SignerMessageBuilderFactory signerMessageBuilderFactory = new SignerMessageBuilderFactory(
            mock(ReceiptStore.class)
        );

        Keccak256 blockHash = createHash(2);
        Block block = mock(Block.class);
        TransactionReceipt txReceipt = mock(TransactionReceipt.class);
        TransactionInfo txInfo = mock(TransactionInfo.class);
        when(block.getHash()).thenReturn(blockHash);
        when(blockStore.getBlockByHash(blockHash.getBytes())).thenReturn(block);
        when(txInfo.getReceipt()).thenReturn(txReceipt);
        when(txInfo.getBlockHash()).thenReturn(blockHash.getBytes());
        Coin pegoutAmount = pegout.getOutputSum();
        when(txReceipt.getLogInfoList()).thenReturn(List.of(
            createReleaseRequestedLog(pegoutCreationRskTxHash, pegout.getHash(), pegoutAmount),
            createPegoutTransactionCreatedLog(
                pegout.getHash(),
                UtxoUtils.encodeOutpointValues(Collections.singletonList(pegout.getInputSum()))
            )
        ));
        when(receiptStore.getInMainChain(pegoutCreationRskTxHash.getBytes(), blockStore)).thenReturn(Optional.of(txInfo));

        ReleaseCreationInformationGetter releaseCreationInformationGetter =
            new ReleaseCreationInformationGetter(
                receiptStore, blockStore
            );

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        btcReleaseClient.setup(
            signer,
            signerMessageBuilderFactory,
            releaseCreationInformationGetter,
            mock(ReleaseRequirementsEnforcer.class)
        );

        btcReleaseClient.start(federation);

        // At this point there is nothing in the pegouts signed cache,
        // so it should not throw an exception
        assertDoesNotThrow(
            () -> btcReleaseClient.validateTxIsNotCached(pegoutCreationRskTxHash));

        // Start first round of execution
        ethereumListener.get().onBestBlock(bestBlock, Collections.emptyList());

        // After the first round of execution, we should throw an exception
        // since we have signed the pegout and sent it to the bridge
        assertThrows(FederatorAlreadySignedException.class,
            () -> btcReleaseClient.validateTxIsNotCached(pegoutCreationRskTxHash));

        // Execute second round of execution
        ethereumListener.get().onBestBlock(bestBlock, Collections.emptyList());

        // Verify we only send the add_signature tx to the bridge once
        // throughout both rounds of execution
        verify(federatorSupport, times(1)).addSignature(
            anyList(),
            any(byte[].class)
        );
    }

    @Test
    void onBestBlock_whenPegoutTxIsCachedWithInvalidTimestamp_shouldSignSamePegoutTxAgain() throws Exception {
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        List<BtcECKey> federationKeys = TestUtils.getFederationPrivateKeys(20);
        Federation federation = TestUtils.createP2shP2wshErpFederation(params, federationKeys);
        FederationMember federationMember = federation.getMembers().get(0);
        BtcTransaction pegout = TestUtils.createBtcTransaction(params, federation);
        Keccak256 pegoutCreationRskTxHash = createHash(0);
        SortedMap<Keccak256, BtcTransaction> rskTxsWaitingForSignatures = new TreeMap<>();
        rskTxsWaitingForSignatures.put(pegoutCreationRskTxHash, pegout);
        StateForFederator stateForFederator = new StateForFederator(rskTxsWaitingForSignatures);

        Ethereum ethereum = mock(Ethereum.class);
        AtomicReference<EthereumListener> ethereumListener = new AtomicReference<>();
        doAnswer((InvocationOnMock invocation) -> {
            ethereumListener.set((EthereumListener) invocation.getArguments()[0]);
            return null;
        }).when(ethereum).addListener(any(EthereumListener.class));

        doReturn(stateForFederator).when(federatorSupport).getStateForFederator();
        doReturn(federationMember).when(federatorSupport).getFederationMember();

        BtcECKey fedKey = new BtcECKey();
        ECPublicKey signerPublicKey = new ECPublicKey(fedKey.getPubKey());

        doReturn(signerPublicKey).when(signer).getPublicKey(BTC.getKeyId());
        doReturn(1).when(signer).getVersionForKeyId(ArgumentMatchers.any(KeyId.class));
        BtcECKey federatorPrivateKey = findPrivateKey(federationMember, federationKeys);
        doReturn(createTxSignature(pegout, 0, federatorPrivateKey)).when(signer).sign(any(KeyId.class), any(SignerMessage.class));
        SignerMessageBuilderFactory signerMessageBuilderFactory = new SignerMessageBuilderFactory(
            mock(ReceiptStore.class)
        );

        Keccak256 blockHash = createHash(2);
        Block block = mock(Block.class);
        TransactionReceipt txReceipt = mock(TransactionReceipt.class);
        TransactionInfo txInfo = mock(TransactionInfo.class);
        when(block.getHash()).thenReturn(blockHash);
        when(blockStore.getBlockByHash(blockHash.getBytes())).thenReturn(block);
        when(txInfo.getReceipt()).thenReturn(txReceipt);
        when(txInfo.getBlockHash()).thenReturn(blockHash.getBytes());
        Coin pegoutAmount = pegout.getOutputSum();
        when(txReceipt.getLogInfoList()).thenReturn(List.of(
            createReleaseRequestedLog(pegoutCreationRskTxHash, pegout.getHash(), pegoutAmount),
            createPegoutTransactionCreatedLog(
                pegout.getHash(),
                UtxoUtils.encodeOutpointValues(Collections.singletonList(pegout.getInputSum()))
            )
        ));
        when(receiptStore.getInMainChain(pegoutCreationRskTxHash.getBytes(), blockStore)).thenReturn(Optional.of(txInfo));

        ReleaseCreationInformationGetter releaseCreationInformationGetter =
            new ReleaseCreationInformationGetter(
                receiptStore, blockStore
            );

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        Clock baseClock = Clock.fixed(Instant.ofEpochMilli(0), ZoneId.systemDefault());
        PegoutSignedCache pegoutSignedCache = new PegoutSignedCacheImpl(PEGOUT_SIGNED_CACHE_TTL, baseClock);
        Field field = btcReleaseClient.getClass().getDeclaredField("pegoutSignedCache");
        field.setAccessible(true);
        field.set(btcReleaseClient, pegoutSignedCache);

        btcReleaseClient.setup(
            signer,
            signerMessageBuilderFactory,
            releaseCreationInformationGetter,
            mock(ReleaseRequirementsEnforcer.class)
        );

        btcReleaseClient.start(federation);

        // Start first round of execution
        ethereumListener.get().onBestBlock(bestBlock, Collections.emptyList());

        // Ensure the pegout tx becomes invalid by advancing the clock 1 hour
        field = pegoutSignedCache.getClass().getDeclaredField("clock");
        field.setAccessible(true);
        field.set(pegoutSignedCache, Clock.offset(baseClock, Duration.ofHours(1)));

        // At this point the pegout tx is invalid in the pegouts signed cache,
        // so it should not throw an exception
        assertDoesNotThrow(
            () -> btcReleaseClient.validateTxIsNotCached(pegoutCreationRskTxHash));

        // Execute second round of execution
        ethereumListener.get().onBestBlock(bestBlock, Collections.emptyList());

        // Verify we send the add_signature tx to the bridge twice
        // throughout both rounds of execution
        verify(federatorSupport, times(2)).addSignature(
            anyList(),
            any(byte[].class)
        );
    }

    @Test
    void onBestBlock_whenOnlySvpSpendTxWaitingForSignaturesIsAvailable_shouldAddSignature() throws Exception {
        // Arrange
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        List<BtcECKey> federationKeys = TestUtils.getFederationPrivateKeys(20);
        Federation proposedFederation = TestUtils.createP2shP2wshErpFederation(params, federationKeys);
        FederationMember federationMember = proposedFederation.getMembers().get(0);
        BtcTransaction svpSpendTx = TestUtils.createBtcTransaction(params, proposedFederation);
        Keccak256 svpSpendCreationRskTxHash = createHash(0);
        Map.Entry<Keccak256, BtcTransaction> svpSpendTxWFS = new AbstractMap.SimpleEntry<>(svpSpendCreationRskTxHash, svpSpendTx);
        StateForProposedFederator stateForProposedFederator = new StateForProposedFederator(svpSpendTxWFS);

        Ethereum ethereum = mock(Ethereum.class);
        AtomicReference<EthereumListener> ethereumListener = new AtomicReference<>();
        doAnswer((InvocationOnMock invocation) -> {
            ethereumListener.set((EthereumListener) invocation.getArguments()[0]);
            return null;
        }).when(ethereum).addListener(any(EthereumListener.class));

        doReturn(federationMember).when(federatorSupport).getFederationMember();
        // return svp spend tx waiting for signatures
        doReturn(Optional.of(stateForProposedFederator)).when(federatorSupport).getStateForProposedFederator();
        // returns zero pegouts waiting for signatures
        doReturn(mock(StateForFederator.class)).when(federatorSupport).getStateForFederator();

        ECPublicKey signerPublicKey = new ECPublicKey(federationMember.getBtcPublicKey().getPubKey());

        doReturn(signerPublicKey).when(signer).getPublicKey(BTC.getKeyId());
        doReturn(1).when(signer).getVersionForKeyId(ArgumentMatchers.any(KeyId.class));
        BtcECKey federatorPrivateKey = findPrivateKey(federationMember, federationKeys);
        doReturn(createTxSignature(svpSpendTx, 0, federatorPrivateKey)).when(signer).sign(any(KeyId.class), any(SignerMessage.class));

        SignerMessageBuilderFactory signerMessageBuilderFactory = new SignerMessageBuilderFactory(
            mock(ReceiptStore.class)
        );

        Keccak256 blockHash = createHash(2);
        Long blockNumber = 0L;
        Block block = mock(Block.class);
        TransactionReceipt txReceipt = mock(TransactionReceipt.class);
        TransactionInfo txInfo = mock(TransactionInfo.class);
        when(block.getHash()).thenReturn(blockHash);
        when(block.getNumber()).thenReturn(blockNumber);
        when(blockStore.getBlockByHash(blockHash.getBytes())).thenReturn(block);
        when(txInfo.getReceipt()).thenReturn(txReceipt);
        when(txInfo.getBlockHash()).thenReturn(blockHash.getBytes());
        Coin svpSpendAmount = svpSpendTx.getOutputSum();
        when(txReceipt.getLogInfoList()).thenReturn(List.of(
            createReleaseRequestedLog(svpSpendCreationRskTxHash, svpSpendTx.getHash(), svpSpendAmount),
            createPegoutTransactionCreatedLog(
                svpSpendTx.getHash(),
                UtxoUtils.encodeOutpointValues(Collections.singletonList(svpSpendTx.getInputSum()))
            )
        ));
        when(receiptStore.getInMainChain(svpSpendCreationRskTxHash.getBytes(), blockStore)).thenReturn(Optional.of(txInfo));

        ReleaseCreationInformationGetter releaseCreationInformationGetter =
            new ReleaseCreationInformationGetter(
                receiptStore, blockStore
            );

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        btcReleaseClient.setup(
            signer,
            signerMessageBuilderFactory,
            releaseCreationInformationGetter,
            mock(ReleaseRequirementsEnforcer.class)
        );

        btcReleaseClient.start(proposedFederation);

        // Act
        ethereumListener.get().onBestBlock(bestBlock, Collections.emptyList());

        // Assert
        verify(federatorSupport).addSignature(
            anyList(),
            any(byte[].class)
        );
    }

    private static PowpegNodeSystemProperties getPowpegNodeSystemProperties(boolean isPegoutEnabled) {
        powpegNodeSystemProperties = mock(PowpegNodeSystemProperties.class);
        when(powpegNodeSystemProperties.getNetworkConstants()).thenReturn(constants);
        when(powpegNodeSystemProperties.getPegoutSignedCacheTtl())
            .thenReturn(PEGOUT_SIGNED_CACHE_TTL);
        when(powpegNodeSystemProperties.isPegoutEnabled()).thenReturn(isPegoutEnabled); //enabled by default
        return powpegNodeSystemProperties;
    }

    @Test
    void onBestBlock_whenSvpSpendTxWaitingForSignaturesIsAvailableWithSignatureFromAnotherFederationMember_shouldSendAddSignature() throws Exception {
        // Arrange
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        List<BtcECKey> federationKeys = TestUtils.getFederationPrivateKeys(9);
        Federation proposedFederation = TestUtils.createP2shP2wshErpFederation(bridgeConstants.getBtcParams(), federationKeys);
        List<Coin> outpointValues = List.of(Coin.valueOf(100_000), Coin.valueOf(200_000));
        BtcTransaction prevTx = new BtcTransaction(params);
        prevTx.addOutput(outpointValues.get(0), proposedFederation.getAddress());
        prevTx.addOutput(outpointValues.get(1), proposedFederation.getAddress());

        BtcTransaction svpSpendTx = new BtcTransaction(params);
        for (int i = 0; i < outpointValues.size(); i++) {
            svpSpendTx.addInput(prevTx.getOutput(i));
            addSpendingFederationBaseScript(
                svpSpendTx,
                i,
                proposedFederation.getRedeemScript(),
                proposedFederation.getFormatVersion()
            );
        }
        svpSpendTx.addOutput(Coin.COIN, new BtcECKey().toAddress(params));
        Sha256Hash svpSpendTxHashBeforeSigning = svpSpendTx.getHash();

        // Sign the svp spend tx
        TestUtils.addSignatures(svpSpendTx, federationKeys.get(0));

        Keccak256 svpSpendCreationRskTxHash = createHash(0);
        Map.Entry<Keccak256, BtcTransaction> svpSpendTxWFS = new AbstractMap.SimpleEntry<>(svpSpendCreationRskTxHash, svpSpendTx);
        StateForProposedFederator stateForProposedFederator = new StateForProposedFederator(svpSpendTxWFS);

        Ethereum ethereum = mock(Ethereum.class);
        AtomicReference<EthereumListener> ethereumListener = new AtomicReference<>();
        doAnswer((InvocationOnMock invocation) -> {
            ethereumListener.set((EthereumListener) invocation.getArguments()[0]);
            return null;
        }).when(ethereum).addListener(any(EthereumListener.class));

        FederationMember federationMember = proposedFederation.getMembers().get(0);
        doReturn(federationMember).when(federatorSupport).getFederationMember();
        // return svp spend tx waiting for signatures
        doReturn(Optional.of(stateForProposedFederator)).when(federatorSupport).getStateForProposedFederator();
        // returns zero pegouts waiting for signatures
        doReturn(mock(StateForFederator.class)).when(federatorSupport).getStateForFederator();

        ECPublicKey signerPublicKey = new ECPublicKey(federationMember.getBtcPublicKey().getPubKey());

        doReturn(signerPublicKey).when(signer).getPublicKey(BTC.getKeyId());
        doReturn(1).when(signer).getVersionForKeyId(ArgumentMatchers.any(KeyId.class));
        setUpSignerForEveryInput(svpSpendTx, findPrivateKey(federationMember, federationKeys));

        SignerMessageBuilderFactory signerMessageBuilderFactory = new SignerMessageBuilderFactory(
            mock(ReceiptStore.class)
        );

        Keccak256 blockHash = createHash(2);
        Long blockNumber = 0L;
        Block block = mock(Block.class);
        TransactionReceipt txReceipt = mock(TransactionReceipt.class);
        TransactionInfo txInfo = mock(TransactionInfo.class);
        when(block.getHash()).thenReturn(blockHash);
        when(block.getNumber()).thenReturn(blockNumber);
        when(blockStore.getBlockByHash(blockHash.getBytes())).thenReturn(block);
        when(txInfo.getReceipt()).thenReturn(txReceipt);
        when(txInfo.getBlockHash()).thenReturn(blockHash.getBytes());
        BitcoinUtils.removeSignaturesFromMultiSigTransaction(svpSpendTx);
        Coin svpSpendAmount = svpSpendTx.getOutputSum();
        when(txReceipt.getLogInfoList()).thenReturn(List.of(
            createReleaseRequestedLog(svpSpendCreationRskTxHash, svpSpendTx.getHash(), svpSpendAmount),
            createPegoutTransactionCreatedLog(
                svpSpendTx.getHash(),
                UtxoUtils.encodeOutpointValues(outpointValues)
            )
        ));
        when(receiptStore.getInMainChain(svpSpendCreationRskTxHash.getBytes(), blockStore)).thenReturn(Optional.of(txInfo));

        ReleaseCreationInformationGetter releaseCreationInformationGetter = new ReleaseCreationInformationGetter(
            receiptStore,
            blockStore
        );

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        btcReleaseClient.setup(
            signer,
            signerMessageBuilderFactory,
            releaseCreationInformationGetter,
            mock(ReleaseRequirementsEnforcer.class)
        );

        btcReleaseClient.start(proposedFederation);

        // Act
        ethereumListener.get().onBestBlock(bestBlock, Collections.emptyList());

        // Assert

        // We should have searched by the expected svp spend tx hash
        BitcoinUtils.removeSignaturesFromMultiSigTransaction(svpSpendTx);
        assertEquals(svpSpendTxHashBeforeSigning, svpSpendTx.getHash());

        // We should have added a signature for the svp spend tx
        verify(federatorSupport).addSignature(
            anyList(),
            any(byte[].class)
        );
    }

    @Test
    void onBestBlock_whenBothPegoutAndSvpSpendTxWaitingForSignaturesAreAvailableAndFederatorIsOnlyPartOfProposedFederation_shouldOnlyAddOneSignature() throws Exception {
        // Arrange
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        int federationMembersCount = 10;
        List<BtcECKey> federationMemberKeys = new ArrayList<>();
        // keys generated with indexes from 0 to 9
        for (int i = 0; i < federationMembersCount; i++) {
            String seed = "seed" + i;
            BtcECKey key = getBtcEcKeyFromSeed(seed);
            federationMemberKeys.add(key);
        }
        Federation federation = TestUtils.createP2shP2wshErpFederation(params, federationMemberKeys);
        BtcTransaction pegout = TestUtils.createBtcTransaction(params, federation);
        Keccak256 pegoutCreationRskTxHash = createHash(0);
        SortedMap<Keccak256, BtcTransaction> rskTxsWaitingForSignatures = new TreeMap<>();
        rskTxsWaitingForSignatures.put(pegoutCreationRskTxHash, pegout);
        StateForFederator stateForFederator = new StateForFederator(rskTxsWaitingForSignatures);

        int proposedFedMembersCount = 11;
        List<BtcECKey> proposedFedMemberKeys = new ArrayList<>();
        // keys generated with indexes from 0 to 10, making sure last member of proposed fed is just part of it
        for (int i = 0; i < proposedFedMembersCount; i++) {
            String seed = "seed" + i;
            BtcECKey key = getBtcEcKeyFromSeed(seed);
            proposedFedMemberKeys.add(key);
        }
        Federation proposedFederation = TestUtils.createP2shP2wshErpFederation(params, proposedFedMemberKeys);
        int lastMemberIndex = proposedFedMembersCount - 1;
        FederationMember federatorJustPartOfProposedFederation = proposedFederation.getMembers().get(lastMemberIndex);
        BtcTransaction svpSpendTx = TestUtils.createBtcTransaction(params, proposedFederation);
        Keccak256 svpSpendCreationRskTxHash = createHash(1);
        Map.Entry<Keccak256, BtcTransaction> svpSpendTxWFS = new AbstractMap.SimpleEntry<>(svpSpendCreationRskTxHash, svpSpendTx);
        StateForProposedFederator stateForProposedFederator = new StateForProposedFederator(svpSpendTxWFS);

        Ethereum ethereum = mock(Ethereum.class);
        AtomicReference<EthereumListener> ethereumListener = new AtomicReference<>();
        doAnswer((InvocationOnMock invocation) -> {
            ethereumListener.set((EthereumListener) invocation.getArguments()[0]);
            return null;
        }).when(ethereum).addListener(any(EthereumListener.class));

        doReturn(federatorJustPartOfProposedFederation).when(federatorSupport).getFederationMember();
        // returns pegout waiting for signatures
        doReturn(stateForFederator).when(federatorSupport).getStateForFederator();
        // return svp spend tx waiting for signatures
        doReturn(Optional.of(stateForProposedFederator)).when(federatorSupport).getStateForProposedFederator();

        ECPublicKey signerPublicKey = new ECPublicKey(federatorJustPartOfProposedFederation.getBtcPublicKey().getPubKey());

        doReturn(signerPublicKey).when(signer).getPublicKey(BTC.getKeyId());
        doReturn(1).when(signer).getVersionForKeyId(ArgumentMatchers.any(KeyId.class));
        BtcECKey federatorPrivateKey = findPrivateKey(federatorJustPartOfProposedFederation, proposedFedMemberKeys);
        doReturn(createTxSignature(svpSpendTx, 0, federatorPrivateKey)).when(signer).sign(any(KeyId.class), any(SignerMessage.class));

        SignerMessageBuilderFactory signerMessageBuilderFactory = new SignerMessageBuilderFactory(
            mock(ReceiptStore.class)
        );

        // pegout
        Keccak256 blockHash = createHash(2);
        Long blockNumber = 0L;
        Block block = mock(Block.class);
        TransactionReceipt txReceipt = mock(TransactionReceipt.class);
        TransactionInfo txInfo = mock(TransactionInfo.class);
        when(block.getHash()).thenReturn(blockHash);
        when(block.getNumber()).thenReturn(blockNumber);
        when(blockStore.getBlockByHash(blockHash.getBytes())).thenReturn(block);
        when(txInfo.getReceipt()).thenReturn(txReceipt);
        when(txInfo.getBlockHash()).thenReturn(blockHash.getBytes());
        Coin pegoutAmount = pegout.getOutputSum();
        when(txReceipt.getLogInfoList()).thenReturn(List.of(
            createReleaseRequestedLog(pegoutCreationRskTxHash, pegout.getHash(), pegoutAmount),
            createPegoutTransactionCreatedLog(
                pegout.getHash(),
                UtxoUtils.encodeOutpointValues(Collections.singletonList(pegout.getInputSum()))
            )
        ));
        when(receiptStore.getInMainChain(pegoutCreationRskTxHash.getBytes(), blockStore)).thenReturn(Optional.of(txInfo));

        // svp spend tx
        Keccak256 svpSpendBlockHash = createHash(3);
        Long svpSpendBlockNumber = 1L;
        Block svpSpendBlock = mock(Block.class);
        TransactionReceipt svpSpendTxReceipt = mock(TransactionReceipt.class);
        TransactionInfo svpSpendTxInfo = mock(TransactionInfo.class);
        when(svpSpendBlock.getHash()).thenReturn(svpSpendBlockHash);
        when(svpSpendBlock.getNumber()).thenReturn(svpSpendBlockNumber);
        when(blockStore.getBlockByHash(svpSpendBlockHash.getBytes())).thenReturn(svpSpendBlock);
        when(svpSpendTxInfo.getReceipt()).thenReturn(svpSpendTxReceipt);
        when(svpSpendTxInfo.getBlockHash()).thenReturn(svpSpendBlockHash.getBytes());
        Coin svpSpendAmount = svpSpendTx.getOutputSum();
        when(svpSpendTxReceipt.getLogInfoList()).thenReturn(List.of(
            createReleaseRequestedLog(svpSpendCreationRskTxHash, svpSpendTx.getHash(), svpSpendAmount),
            createPegoutTransactionCreatedLog(
                svpSpendTx.getHash(),
                UtxoUtils.encodeOutpointValues(Collections.singletonList(svpSpendTx.getInputSum()))
            )
        ));
        when(receiptStore.getInMainChain(svpSpendCreationRskTxHash.getBytes(), blockStore)).thenReturn(Optional.of(svpSpendTxInfo));

        ReleaseCreationInformationGetter releaseCreationInformationGetter = new ReleaseCreationInformationGetter(
            receiptStore,
            blockStore
        );

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        btcReleaseClient.setup(
            signer,
            signerMessageBuilderFactory,
            releaseCreationInformationGetter,
            mock(ReleaseRequirementsEnforcer.class)
        );

        btcReleaseClient.start(proposedFederation);

        // Act
        ethereumListener.get().onBestBlock(bestBlock, Collections.emptyList());

        // Assert
        verify(federatorSupport).addSignature(
            anyList(),
            any(byte[].class)
        );
    }


    @Test
    void onBestBlock_whenBothPegoutAndSvpSpendTxWaitingForSignaturesIsAvailable_shouldAddSignatureForBoth() throws Exception {
        // Arrange
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        List<BtcECKey> keys = Stream.generate(BtcECKey::new).limit(9).toList();
        BtcECKey fedKey = keys.get(0);
        FederationMember federationMember = FederationMember.getFederationMembersFromKeys(keys).get(0);
        Federation federation = TestUtils.createP2shP2wshErpFederation(params, keys);
        BtcTransaction pegout = TestUtils.createBtcTransaction(params, federation);
        Keccak256 pegoutCreationRskTxHash = createHash(0);
        SortedMap<Keccak256, BtcTransaction> rskTxsWaitingForSignatures = new TreeMap<>();
        rskTxsWaitingForSignatures.put(pegoutCreationRskTxHash, pegout);
        StateForFederator stateForFederator = new StateForFederator(rskTxsWaitingForSignatures);

        List<BtcECKey> proposedKeys = Stream.generate(BtcECKey::new).limit(8).collect(Collectors.toList());
        proposedKeys.add(fedKey);
        Federation proposedFederation = TestUtils.createP2shP2wshErpFederation(params, proposedKeys);
        BtcTransaction svpSpendTx = TestUtils.createBtcTransaction(params, proposedFederation);
        Keccak256 svpSpendCreationRskTxHash = createHash(1);
        Map.Entry<Keccak256, BtcTransaction> svpSpendTxWFS = new AbstractMap.SimpleEntry<>(svpSpendCreationRskTxHash, svpSpendTx);
        StateForProposedFederator stateForProposedFederator = new StateForProposedFederator(svpSpendTxWFS);

        Ethereum ethereum = mock(Ethereum.class);
        AtomicReference<EthereumListener> ethereumListener = new AtomicReference<>();
        doAnswer((InvocationOnMock invocation) -> {
            ethereumListener.set((EthereumListener) invocation.getArguments()[0]);
            return null;
        }).when(ethereum).addListener(any(EthereumListener.class));

        doReturn(federationMember).when(federatorSupport).getFederationMember();
        // returns pegout waiting for signatures
        doReturn(stateForFederator).when(federatorSupport).getStateForFederator();
        // return svp spend tx waiting for signatures
        doReturn(Optional.of(stateForProposedFederator)).when(federatorSupport).getStateForProposedFederator();

        ECPublicKey signerPublicKey = new ECPublicKey(fedKey.getPubKey());

        doReturn(signerPublicKey).when(signer).getPublicKey(BTC.getKeyId());
        doReturn(1).when(signer).getVersionForKeyId(ArgumentMatchers.any(KeyId.class));
        BtcECKey federatorPrivateKey = findPrivateKey(federationMember, keys);
        setUpSignerForEveryInput(pegout, federatorPrivateKey);
        setUpSignerForEveryInput(svpSpendTx, federatorPrivateKey);

        SignerMessageBuilderFactory signerMessageBuilderFactory = new SignerMessageBuilderFactory(
            mock(ReceiptStore.class)
        );

        // pegout
        Keccak256 blockHash = createHash(2);
        Long blockNumber = 0L;
        Block block = mock(Block.class);
        TransactionReceipt txReceipt = mock(TransactionReceipt.class);
        TransactionInfo txInfo = mock(TransactionInfo.class);
        when(block.getHash()).thenReturn(blockHash);
        when(block.getNumber()).thenReturn(blockNumber);
        when(blockStore.getBlockByHash(blockHash.getBytes())).thenReturn(block);
        when(txInfo.getReceipt()).thenReturn(txReceipt);
        when(txInfo.getBlockHash()).thenReturn(blockHash.getBytes());
        Coin pegoutAmount = pegout.getOutputSum();
        when(txReceipt.getLogInfoList()).thenReturn(List.of(
            createReleaseRequestedLog(pegoutCreationRskTxHash, pegout.getHash(), pegoutAmount),
            createPegoutTransactionCreatedLog(
                pegout.getHash(),
                UtxoUtils.encodeOutpointValues(Collections.singletonList(pegout.getInputSum()))
            )
        ));
        when(receiptStore.getInMainChain(pegoutCreationRskTxHash.getBytes(), blockStore)).thenReturn(Optional.of(txInfo));

        // svp spend tx
        Keccak256 svpSpendBlockHash = createHash(3);
        Long svpSpendBlockNumber = 1L;
        Block svpSpendBlock = mock(Block.class);
        TransactionReceipt svpSpendTxReceipt = mock(TransactionReceipt.class);
        TransactionInfo svpSpendTxInfo = mock(TransactionInfo.class);
        when(svpSpendBlock.getHash()).thenReturn(svpSpendBlockHash);
        when(svpSpendBlock.getNumber()).thenReturn(svpSpendBlockNumber);
        when(blockStore.getBlockByHash(svpSpendBlockHash.getBytes())).thenReturn(svpSpendBlock);
        when(svpSpendTxInfo.getReceipt()).thenReturn(svpSpendTxReceipt);
        when(svpSpendTxInfo.getBlockHash()).thenReturn(svpSpendBlockHash.getBytes());
        Coin svpSpendAmount = svpSpendTx.getOutputSum();
        when(svpSpendTxReceipt.getLogInfoList()).thenReturn(List.of(
            createReleaseRequestedLog(svpSpendCreationRskTxHash, svpSpendTx.getHash(), svpSpendAmount),
            createPegoutTransactionCreatedLog(
                svpSpendTx.getHash(),
                UtxoUtils.encodeOutpointValues(Collections.singletonList(svpSpendTx.getInputSum()))
            )
        ));
        when(receiptStore.getInMainChain(svpSpendCreationRskTxHash.getBytes(), blockStore)).thenReturn(Optional.of(svpSpendTxInfo));

        ReleaseCreationInformationGetter releaseCreationInformationGetter =
            new ReleaseCreationInformationGetter(
                receiptStore, blockStore
            );

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        btcReleaseClient.setup(
            signer,
            signerMessageBuilderFactory,
            releaseCreationInformationGetter,
            mock(ReleaseRequirementsEnforcer.class)
        );

        btcReleaseClient.start(federation);
        btcReleaseClient.start(proposedFederation);

        // Act
        ethereumListener.get().onBestBlock(bestBlock, Collections.emptyList());

        // Assert
        verify(federatorSupport, times(2)).addSignature(
            anyList(),
            any(byte[].class)
        );
    }

    @Test
    void onBestBlock_whenSvpSpendTxIsNotReadyToBeSigned_shouldNotAddSignature() throws Exception {
        // Arrange
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        Federation proposedFederation = TestUtils.createP2shP2wshErpFederation(params, 20);
        FederationMember federationMember = proposedFederation.getMembers().get(0);
        BtcTransaction svpSpendTx = TestUtils.createBtcTransaction(params, proposedFederation);
        Keccak256 svpSpendCreationRskTxHash = createHash(0);
        Map.Entry<Keccak256, BtcTransaction> svpSpendTxWFS = new AbstractMap.SimpleEntry<>(svpSpendCreationRskTxHash, svpSpendTx);
        StateForProposedFederator stateForProposedFederator = new StateForProposedFederator(svpSpendTxWFS);

        Ethereum ethereum = mock(Ethereum.class);
        AtomicReference<EthereumListener> ethereumListener = new AtomicReference<>();
        doAnswer((InvocationOnMock invocation) -> {
            ethereumListener.set((EthereumListener) invocation.getArguments()[0]);
            return null;
        }).when(ethereum).addListener(any(EthereumListener.class));

        doReturn(federationMember).when(federatorSupport).getFederationMember();
        // return svp spend tx waiting for signatures
        doReturn(Optional.of(stateForProposedFederator)).when(federatorSupport).getStateForProposedFederator();
        // returns zero pegouts waiting for signatures
        doReturn(mock(StateForFederator.class)).when(federatorSupport).getStateForFederator();

        ECKey ecKey = new ECKey();
        ECPublicKey signerPublicKey = new ECPublicKey(federationMember.getBtcPublicKey().getPubKey());

        doReturn(signerPublicKey).when(signer).getPublicKey(BTC.getKeyId());
        doReturn(1).when(signer).getVersionForKeyId(ArgumentMatchers.any(KeyId.class));
        doReturn(ecKey.doSign(new byte[]{})).when(signer).sign(any(KeyId.class), any(SignerMessage.class));

        SignerMessageBuilderFactory signerMessageBuilderFactory = new SignerMessageBuilderFactory(
            mock(ReceiptStore.class)
        );

        // block is the best block, which will not pass the confirmation difference
        Keccak256 blockHash = bestBlock.getHash();
        Long blockNumber = bestBlock.getNumber();
        Block block = bestBlock;
        TransactionReceipt txReceipt = mock(TransactionReceipt.class);
        TransactionInfo txInfo = mock(TransactionInfo.class);
        when(block.getHash()).thenReturn(blockHash);
        when(block.getNumber()).thenReturn(blockNumber);
        when(blockStore.getBlockByHash(blockHash.getBytes())).thenReturn(block);
        when(txInfo.getReceipt()).thenReturn(txReceipt);
        when(txInfo.getBlockHash()).thenReturn(blockHash.getBytes());
        when(receiptStore.getInMainChain(svpSpendCreationRskTxHash.getBytes(), blockStore)).thenReturn(Optional.of(txInfo));

        ReleaseCreationInformationGetter releaseCreationInformationGetter =
            new ReleaseCreationInformationGetter(
                receiptStore, blockStore
            );

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        btcReleaseClient.setup(
            signer,
            signerMessageBuilderFactory,
            releaseCreationInformationGetter,
            mock(ReleaseRequirementsEnforcer.class)
        );

        btcReleaseClient.start(proposedFederation);

        // Act
        ethereumListener.get().onBestBlock(bestBlock, Collections.emptyList());

        // Assert
        verify(federatorSupport, never()).addSignature(
            anyList(),
            any(byte[].class)
        );
    }


    @Test
    void onBestBlock_return_when_node_is_syncing() throws BtcReleaseClientException {
        // Arrange
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        Federation federation = TestUtils.createP2shP2wshErpFederation(params, 20);
        FederationMember federationMember = federation.getMembers().get(0);

        Ethereum ethereum = mock(Ethereum.class);
        AtomicReference<EthereumListener> ethereumListener = new AtomicReference<>();

        doAnswer((InvocationOnMock invocation) -> {
            ethereumListener.set((EthereumListener) invocation.getArguments()[0]);
            return null;
        }).when(ethereum).addListener(ArgumentMatchers.any(EthereumListener.class));

        doReturn(federationMember).when(federatorSupport).getFederationMember();

        NodeBlockProcessor nodeBlockProcessor = mock(NodeBlockProcessor.class);
        when(nodeBlockProcessor.hasBetterBlockToSync()).thenReturn(true);

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            nodeBlockProcessor
        );
        btcReleaseClient.setup(
            mock(ECDSASigner.class),
            mock(SignerMessageBuilderFactory.class),
            mock(ReleaseCreationInformationGetter.class),
            mock(ReleaseRequirementsEnforcer.class)
        );
        btcReleaseClient.start(federation);

        // Act
        ethereumListener.get().onBestBlock(bestBlock, null);

        // Assert
        verify(federatorSupport, never()).getStateForFederator();
    }

    @Test
    void onBestBlock_return_when_pegout_is_disabled() throws BtcReleaseClientException {
        // Arrange
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(false);
        Federation federation = TestUtils.createP2shP2wshErpFederation(params, 20);
        FederationMember federationMember = federation.getMembers().get(0);

        Ethereum ethereum = mock(Ethereum.class);
        AtomicReference<EthereumListener> ethereumListener = new AtomicReference<>();

        doAnswer((InvocationOnMock invocation) -> {
            ethereumListener.set((EthereumListener) invocation.getArguments()[0]);
            return null;
        }).when(ethereum).addListener(any(EthereumListener.class));

        doReturn(federationMember).when(federatorSupport).getFederationMember();

        NodeBlockProcessor nodeBlockProcessor = mock(NodeBlockProcessor.class);
        when(nodeBlockProcessor.hasBetterBlockToSync()).thenReturn(false);

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            nodeBlockProcessor
        );
        btcReleaseClient.setup(
            mock(ECDSASigner.class),
            mock(SignerMessageBuilderFactory.class),
            mock(ReleaseCreationInformationGetter.class),
            mock(ReleaseRequirementsEnforcer.class)
        );
        btcReleaseClient.start(federation);

        // Act
        ethereumListener.get().onBestBlock(bestBlock, null);

        // Assert
        verify(federatorSupport, never()).getStateForFederator();
    }

    @Test
    void onBlock_return_when_node_is_syncing() {
        // Arrange
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        Federation federation = TestUtils.createP2shP2wshErpFederation(params, 20);
        FederationMember federationMember = federation.getMembers().get(0);

        Ethereum ethereum = mock(Ethereum.class);
        AtomicReference<EthereumListener> ethereumListener = new AtomicReference<>();

        doAnswer((InvocationOnMock invocation) -> {
            ethereumListener.set((EthereumListener) invocation.getArguments()[0]);
            return null;
        }).when(ethereum).addListener(any(EthereumListener.class));

        doReturn(federationMember).when(federatorSupport).getFederationMember();

        NodeBlockProcessor nodeBlockProcessor = mock(NodeBlockProcessor.class);
        when(nodeBlockProcessor.hasBetterBlockToSync()).thenReturn(true);

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            nodeBlockProcessor
        );
        btcReleaseClient.start(federation);

        List<TransactionReceipt> receipts = new ArrayList<>();
        TransactionReceipt transactionReceipt = mock(TransactionReceipt.class);
        receipts.add(transactionReceipt);

        // Act
        ethereumListener.get().onBlock(null, receipts);

        // Assert
        verify(nodeBlockProcessor, times(1)).hasBetterBlockToSync();
        verifyNoInteractions(transactionReceipt);
    }

    @Test
    void onBlock_return_when_pegout_is_disabled() {
        // Arrange
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(false);
        Federation federation = TestUtils.createP2shP2wshErpFederation(params, 20);
        FederationMember federationMember = federation.getMembers().get(0);

        Ethereum ethereum = mock(Ethereum.class);
        AtomicReference<EthereumListener> ethereumListener = new AtomicReference<>();

        doAnswer((InvocationOnMock invocation) -> {
            ethereumListener.set((EthereumListener) invocation.getArguments()[0]);
            return null;
        }).when(ethereum).addListener(any(EthereumListener.class));

        doReturn(federationMember).when(federatorSupport).getFederationMember();

        NodeBlockProcessor nodeBlockProcessor = mock(NodeBlockProcessor.class);
        when(nodeBlockProcessor.hasBetterBlockToSync()).thenReturn(false);

        BtcReleaseClient btcReleaseClient = new BtcReleaseClient(
            ethereum,
            federatorSupport,
            powpegNodeSystemProperties,
            nodeBlockProcessor
        );
        btcReleaseClient.start(federation);

        List<TransactionReceipt> receipts = new ArrayList<>();
        TransactionReceipt transactionReceipt = mock(TransactionReceipt.class);
        receipts.add(transactionReceipt);

        // Act
        ethereumListener.get().onBlock(null, receipts);

        // Assert
        verifyNoInteractions(transactionReceipt);
    }

    @Test
    void validateTxCanBeSigned_fast_bridge_ok() throws Exception {
        // Create a StandardMultisigFederation
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        Federation federation = TestUtils.createP2shP2wshErpFederation(params, 20);

        // Create fast bridge redeem script
        Keccak256 flyoverDerivationHash = createHash(1);
        Script flyoverRedeemScript = FlyoverRedeemScriptBuilderImpl.builder().of(
            flyoverDerivationHash,
            federation.getRedeemScript()
        );

        // Create a tx from the Fed to a random btc address
        BtcTransaction releaseTx = createReleaseTxAndAddInput(federation, flyoverRedeemScript);

        BtcECKey fed1Key = federation.getBtcPublicKeys().get(0);
        ECPublicKey signerPublicKey = new ECPublicKey(fed1Key.getPubKey());

        test_validateTxCanBeSigned(federation, releaseTx, signerPublicKey);
    }

    @Test
    void validateTxCanBeSigned_federatorAlreadySigned() throws Exception {
        // Arrange
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        BtcECKey federator1PrivKey = new BtcECKey();
        BtcECKey federator2PrivKey = new BtcECKey();
        Federation federation = TestUtils.createP2shP2wshErpFederation(params, List.of(federator1PrivKey, federator2PrivKey));
        FederationMember federationMember = federation.getMembers().get(0);

        // Create a tx from the Fed to a random btc address, signed by federator 1
        BtcTransaction releaseTx = TestUtils.createBtcTransaction(params, federation);
        TestUtils.addSignatures(releaseTx, federator1PrivKey);

        ECPublicKey signerPublicKey = new ECPublicKey(federator1PrivKey.getPubKey());
        Mockito.doReturn(signerPublicKey).when(signer).getPublicKey(ArgumentMatchers.any(KeyId.class));

        doReturn(federationMember).when(federatorSupport).getFederationMember();

        client = new BtcReleaseClient(
            mock(Ethereum.class),
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        client.setup(
            signer,
            mock(SignerMessageBuilderFactory.class),
            mock(ReleaseCreationInformationGetter.class),
            mock(ReleaseRequirementsEnforcer.class)
        );

        client.start(federation);

        Keccak256 rskTxHash = mock(Keccak256.class);
        ReleaseCreationInformation releaseCreationInformation = new ReleaseCreationInformation(
            mock(Block.class),
            mock(TransactionReceipt.class),
            rskTxHash,
            releaseTx,
            List.of(releaseTx.getInput(0).getValue())
        );

        // Act
        assertThrows(FederatorAlreadySignedException.class, () -> client.validateTxIsNotAlreadySigned(releaseCreationInformation, releaseTx));
    }

    @Test
    void validateTxCanBeSigned_federationCantSign() throws Exception {
        // Arrange
        powpegNodeSystemProperties = getPowpegNodeSystemProperties(true);
        Federation federation = TestUtils.createP2shP2wshErpFederation(params, 20);

        // Create a tx from the Fed to a random btc address
        BtcTransaction releaseTx = new BtcTransaction(params);
        TransactionInput releaseInput = TestUtils.createTransactionInput(params, releaseTx, federation);
        releaseTx.addInput(releaseInput);

        BtcECKey fed1Key = federation.getBtcPublicKeys().get(0);
        ECPublicKey signerPublicKey = new ECPublicKey(fed1Key.getPubKey());
        Mockito.doReturn(signerPublicKey).when(signer).getPublicKey(ArgumentMatchers.any(KeyId.class));

        client = new BtcReleaseClient(
            mock(Ethereum.class),
            mock(FederatorSupport.class),
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );
        client.setup(
            signer,
            mock(SignerMessageBuilderFactory.class),
            mock(ReleaseCreationInformationGetter.class),
            mock(ReleaseRequirementsEnforcer.class)
        );

        // Act
        assertThrows(FederationCantSignException.class, () -> client.validateTxCanBeSigned(releaseTx));
    }

    private void test_validateTxCanBeSigned(
        Federation federation,
        BtcTransaction releaseTx,
        ECPublicKey signerPublicKey
    ) throws Exception {
        FederationMember federationMember = federation.getMembers().get(0);
        doReturn(federationMember).when(federatorSupport).getFederationMember();
        doReturn(signerPublicKey).when(signer).getPublicKey(any(KeyId.class));

        client = new BtcReleaseClient(
            mock(Ethereum.class),
            federatorSupport,
            powpegNodeSystemProperties,
            mock(NodeBlockProcessor.class)
        );

        client.setup(
            signer,
            mock(SignerMessageBuilderFactory.class),
            mock(ReleaseCreationInformationGetter.class),
            mock(ReleaseRequirementsEnforcer.class)
        );
        client.start(federation);

        // Act
        client.validateTxCanBeSigned(releaseTx);
    }

    private BtcTransaction createReleaseTxAndAddInput(Federation federation, Script redeemScript) {
        BtcTransaction releaseTx = new BtcTransaction(params);
        TransactionInput releaseInput = TestUtils.createTransactionInput(
            params,
            releaseTx,
            federation,
            redeemScript
        );
        releaseTx.addInput(releaseInput);

        return releaseTx;
    }

    private static ECKey.ECDSASignature createTxSignature(BtcTransaction tx, int inputIndex, BtcECKey privateKey) {
        Sha256Hash sigHash = calculateInputSigHash(tx, inputIndex);
        BtcECKey.ECDSASignature signature = privateKey.sign(sigHash);
        return new ECKey.ECDSASignature(signature.r, signature.s);
    }

    private static Sha256Hash calculateInputSigHash(BtcTransaction tx, int inputIndex) {
        List<Coin> outpointValues = tx.getInputs().stream().map(TransactionInput::getValue).toList();
        return new SegwitSigHashCalculatorImpl(outpointValues).calculate(tx, inputIndex);
    }

    private static BtcECKey findPrivateKey(FederationMember member, List<BtcECKey> privateKeys) {
        return privateKeys.stream()
            .filter(key -> Arrays.equals(key.getPubKey(), member.getBtcPublicKey().getPubKey()))
            .findFirst()
            .orElseThrow();
    }
}
